package dev.thenapply.pgpreview.cli;

import dev.thenapply.pgpreview.report.Json;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** The few GitHub calls needed to keep one comment up to date. */
final class GitHub {
  static final String MARKER = "<!-- pgpreview -->";

  /** The token may not write here, which is normal in pull requests from forks and Dependabot. */
  static final class Forbidden extends IOException {
    private static final long serialVersionUID = 1L;

    Forbidden(String message) {
      super(message);
    }
  }

  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
  private final String api;
  private final String repo;
  private final String token;

  GitHub(String api, String repo, String token) {
    if (!repo.matches("[\\w.-]+/[\\w.-]+")) throw new Usage("Not a repository name: " + repo);
    if (token == null || token.isBlank()) throw new Usage("A token is needed to comment: set GITHUB_TOKEN");
    this.api = api;
    this.repo = repo;
    this.token = token;
  }

  /**
   * The open pull request whose last commit is this one, or 0. The answer comes from GitHub and
   * not from the report, which the author of a fork can alter.
   */
  int pullRequest(String owner, String branch, String sha) throws IOException, InterruptedException {
    String head = URLEncoder.encode(owner + ":" + branch, StandardCharsets.UTF_8);
    for (Object o : list(send("GET", "/pulls?state=open&per_page=100&head=" + head, null))) {
      if (sha.equals(path(o, "head", "sha"))) return Integer.parseInt(String.valueOf(path(o, "number")));
    }
    return 0;
  }

  /** Changes the comment of an earlier run, or writes the first one. */
  void comment(int number, String body, boolean onlyUpdate) throws IOException, InterruptedException {
    String text = MARKER + "\n" + body;
    for (int page = 1; page <= 30; page++) {
      List<?> comments = list(send("GET", "/issues/" + number + "/comments?per_page=100&page=" + page, null));
      for (Object c : comments) {
        // Only a bot's: anybody could write the marker in a comment of their own.
        if ("Bot".equals(path(c, "user", "type")) && String.valueOf(path(c, "body")).startsWith(MARKER)) {
          send("PATCH", "/issues/comments/" + path(c, "id"), Json.write(Map.of("body", text)));
          return;
        }
      }
      if (comments.size() < 100) break;
    }
    if (!onlyUpdate) send("POST", "/issues/" + number + "/comments", Json.write(Map.of("body", text)));
  }

  private Object send(String method, String path, String body) throws IOException, InterruptedException {
    HttpRequest r = HttpRequest.newBuilder(URI.create(api + "/repos/" + repo + path)).timeout(Duration.ofSeconds(30))
        .header("Authorization", "Bearer " + token).header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
        .header("User-Agent", "pgpreview")
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
    for (int attempt = 1; ; attempt++) {
      var answer = http.send(r, HttpResponse.BodyHandlers.ofString());
      int s = answer.statusCode();
      if (s < 300) return Json.parse(answer.body());
      if (s >= 500 && attempt < 3) {
        Thread.sleep(1000L * attempt);
        continue;
      }
      String what = "GitHub answered " + s + " to " + method + " " + path.replaceFirst("\\?.*", "");
      if (s == 403 || s == 401) throw new Forbidden(what + ": the token cannot do it");
      throw new IOException(what);
    }
  }

  private static List<?> list(Object o) throws IOException {
    if (o instanceof List<?> l) return l;
    throw new IOException("GitHub answered something unexpected");
  }

  static Object path(Object o, String... names) {
    for (String n : names) o = o instanceof Map<?, ?> m ? m.get(n) : null;
    return o;
  }
}
