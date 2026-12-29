package dev.thenapply.pgpreview.internal;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Capability;
import dev.thenapply.pgpreview.PgPreviewException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * The throwaway PostgreSQL servers. There is deliberately no way to point at an existing one.
 *
 * <p>Each server has a superuser that watches and a plain role that owns the database and runs the
 * migrations, so their SQL cannot run programs, read files or open connections.
 */
final class Servers implements AutoCloseable {
  static final String WATCHER = "postgres";
  static final String OWNER = "app";
  static final String DATABASE = "app";
  private static final String DATA = "/var/lib/pgpreview/data";
  private static final long MEMORY = 1024L * 1024 * 1024;

  /** @param host address the watcher connects to */
  record Server(GenericContainer<?> container, String host, int port, String password) implements AutoCloseable {
    Connection watcher(String database) throws SQLException {
      return open(database, WATCHER);
    }

    Connection owner(String database) throws SQLException {
      return open(database, OWNER);
    }

    String url(String database) {
      return "jdbc:postgresql://" + host + ":" + port + "/" + database;
    }

    private Connection open(String database, String user) throws SQLException {
      return DriverManager.getConnection(url(database), user, password);
    }

    @Override
    public void close() {
      container.stop();
    }
  }

  private final String image;
  private final String password = HexFormat.of().formatHex(random());
  private final Network network;
  private String copy;
  private String copyId;

  /** @param isolation true demands a network without a way out, false avoids it, null tries it */
  Servers(String image, Boolean isolation) {
    this.image = image;
    this.network = isolation == Boolean.FALSE ? null : internalNetwork(isolation == Boolean.TRUE);
  }

  boolean isolated() {
    return network != null;
  }

  private static byte[] random() {
    byte[] b = new byte[16];
    new SecureRandom().nextBytes(b);
    return b;
  }

  /** Docker Desktop cannot reach container addresses from the host, so there it may not be possible. */
  private static Network internalNetwork(boolean required) {
    boolean linux = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("linux");
    if (!linux && !required) return null;
    try {
      Network n = Network.builder().createNetworkCmdModifier(c -> c.withInternal(true)).build();
      n.getId();
      return n;
    } catch (RuntimeException e) {
      if (required) throw new PgPreviewException("Could not create a network without internet access.", e);
      return null;
    }
  }

  Server first() {
    return start(DockerImageName.parse(image), 2);
  }

  /** Stops the server and keeps its disk as an image: every server started from it is identical. */
  void freeze(Server s) {
    try {
      // The Alpine images of some versions carry su-exec instead of gosu.
      s.container().execInContainer("sh", "-c", "exec $(command -v gosu || command -v su-exec) postgres pg_ctl stop -m fast -D " + DATA);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PgPreviewException("Interrupted while stopping the first server.", e);
    } catch (java.io.IOException | RuntimeException e) {
      // Stopping the server ends the container, sometimes before the command can answer.
    }
    long limit = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (s.container().isRunning()) {
      if (System.nanoTime() > limit) throw new PgPreviewException("The first server did not stop.");
      Thread.onSpinWait();
      java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
    }
    DockerClient docker = DockerClientFactory.instance().client();
    String tag = UUID.randomUUID().toString().substring(0, 12);
    copyId = docker.commitCmd(s.container().getContainerId()).withRepository("pgpreview-copy").withTag(tag)
        .withLabels(Map.of("org.testcontainers", "true", "org.testcontainers.sessionId", DockerClientFactory.SESSION_ID)).exec();
    copy = "pgpreview-copy:" + tag;
    s.close();
  }

  Server copy() {
    return start(DockerImageName.parse(copy), 1);
  }

  private Server start(DockerImageName name, int ready) {
    GenericContainer<?> c = new GenericContainer<>(name)
        .withEnv(Map.of("POSTGRES_PASSWORD", password, "PGDATA", DATA))
        .withCommand("postgres", "-c", "wal_level=logical", "-c", "fsync=off", "-c", "full_page_writes=off",
            "-c", "max_wal_senders=4", "-c", "max_replication_slots=4", "-c", "max_connections=40", "-c", "autovacuum=off")
        .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
            .withMemory(MEMORY).withMemorySwap(MEMORY).withPidsLimit(256L)
            .withCapDrop(Capability.ALL)
            .withCapAdd(Capability.CHOWN, Capability.SETUID, Capability.SETGID, Capability.DAC_OVERRIDE, Capability.FOWNER)
            .withSecurityOpts(List.of("no-new-privileges")))
        .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", ready)
            .withStartupTimeout(Duration.ofSeconds(90)));
    if (network != null) c.withNetwork(network);
    else c.withExposedPorts(5432);
    if (copy != null) c.withImagePullPolicy(i -> false);
    try {
      c.start();
    } catch (RuntimeException e) {
      throw new PgPreviewException("Could not start " + (copy == null ? image : "a copy of the database")
          + ". Is Docker running, and is it a PostgreSQL image?", e);
    }
    if (network == null) return new Server(c, c.getHost(), c.getMappedPort(5432), password);
    String ip = c.getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next().getIpAddress();
    try (Socket s = new Socket()) {
      s.connect(new InetSocketAddress(ip, 5432), 5000);
    } catch (java.io.IOException e) {
      c.stop();
      throw new PgPreviewException("The isolated container cannot be reached from here. This happens with Docker Desktop: "
          + "turn isolation off there, only for migrations you trust.", e);
    }
    return new Server(c, ip, 5432, password);
  }

  @Override
  public void close() {
    if (copyId != null) {
      try {
        DockerClientFactory.instance().client().removeImageCmd(copyId).withForce(true).exec();
      } catch (RuntimeException e) {
        // Testcontainers removes labelled images when the process ends.
      }
    }
    if (network != null) network.close();
  }
}
