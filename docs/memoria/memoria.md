---
title: "pgpreview"
subtitle: "Qué filas cambia de verdad una migración de base de datos, antes de fusionarla"
author: "Carlos Fuentes Navarro"
date: "Diciembre de 2026"
papersize: a4
---

# Resumen

Una migración de base de datos se revisa leyendo su SQL. El efecto, en cambio, depende de las filas que haya cuando se
ejecuta. Una sentencia correcta puede borrar un dato que otra persona añadió la semana anterior, y las pruebas pasan
porque nada se ha roto.

pgpreview es una acción de GitHub que enseña ese efecto en la propia pull request. Arranca un PostgreSQL temporal, aplica
las migraciones que ya están en la rama principal, después las nuevas, y comenta las filas que cambian con su valor antes
y después. También informa del esquema, los bloqueos y las tablas reescritas, y entrega un script de vuelta atrás que ya
se ha probado en una copia. Hay además una librería de Java y una extensión de JUnit.

Se ha probado con **614 migraciones reales de ocho proyectos de código abierto**. En las 146 tablas en las que
cambiaron filas, el resultado coincidió siempre con el de un segundo lector independiente. En una pull request
pequeña añadió entre 12 y 23 segundos.

Es un proyecto propio. No es el encargo de un cliente ni consta que lo use una empresa.

- Código y acción: <https://github.com/carlosfuentesdev/pgpreview>
- Ejemplo del comentario: <https://github.com/carlosfuentesdev/pgpreview/pull/4>
- Librería: <https://central.sonatype.com/artifact/dev.thenapply/pgpreview>

# El caso

## El problema

La idea sale de un fallo en un proyecto propio. Dos ramas cambiaban la misma lista de una fila. Una añadió un elemento y
se fusionó. La otra, escrita antes, volvía a poner la lista entera sin él. El dato desapareció sin ningún error. Este
ejemplo inventado sigue el mismo patrón:

```sql
-- V2, ya fusionada: añade "Continuous integration" al curso 12
-- V3, en revisión: añade "Containers", pero parte de la lista antigua
UPDATE course
SET topics = 'Git, Docker, Testing, Java, SQL, Linux, Containers'
WHERE id = 12;
```

Quien revisa la segunda ve que añade «Containers». Para darse cuenta de lo que falta tendría que recordar cómo quedó la
fila.

## Qué se pide

| Requisito | Cómo se comprueba |
|---|---|
| Decir exactamente qué filas cambian | Un segundo lector, sin código compartido, llega al mismo resultado |
| Señalar la sentencia responsable, también a través de cascadas y triggers | Pruebas con cada caso, y proyectos reales |
| No cambiar el resultado por estar mirando | La migración se ejecuta otra vez sin observar nada y se compara |
| No afirmar lo que no se sabe | Si una sentencia no encontró filas, el informe dice que no es concluyente |
| Proponer una vuelta atrás solo si funciona | Se ejecuta en una copia y se compara con el original |
| Aguantar una pull request hostil | Contenedor aislado, usuario sin privilegios y texto escapado |
| No enseñar datos personales | Valores ocultos según su origen, su columna y su forma |
| No estorbar | Menos de un minuto en una pull request pequeña |

## Qué había ya

El 29 de diciembre de 2026 se revisaron las herramientas publicadas. **squawk** y **eugene** analizan el SQL y avisan de
sentencias peligrosas en tablas con mucho uso; eugene también puede ejecutarlas y medir sus bloqueos. Los servicios que
crean una copia de la base de datos por rama permiten mirar el resultado a mano. No se encontró ninguna herramienta
mantenida que, con migraciones de Flyway, enseñara en la pull request las filas que cambian y la sentencia que lo hizo.

Son herramientas complementarias: aquellas responden a si la sentencia es segura, esta a qué hace.

# Qué hace

```
 AVISO  course · id 12 · topics: se quita 1 elemento · línea 1

   Quitado       Continuous integration
   Añadido       Containers
   Sin cambios   6 elementos

 Vuelta atrás: comprobada. Al deshacer los cambios en una copia,
 el esquema y las filas quedaron como antes.
```

| Parte del informe | De dónde sale |
|---|---|
| Filas añadidas, cambiadas y borradas | Comparación de las tablas completas |
| Elementos de una lista, rutas de un JSON, palabras de un texto | Comparación dentro del valor |
| Sentencia y línea | Registro de escritura de PostgreSQL (WAL) |
| Esquema | Comparación del catálogo |
| Bloqueos y tablas reescritas | Lectura del servidor después de cada sentencia |
| Vuelta atrás | Script generado y ejecutado en una copia |
| Efecto con filas inventadas | Solo si las tablas estaban vacías, y siempre señalado |

Un equipo puede escribir reglas, como «ninguna migración borra clientes» o «ninguna lista pierde elementos». Si se
incumplen, la comprobación falla. Las excepciones se escriben en la migración con su motivo y el comentario las enseña.

# Arquitectura

```
 rama principal                     pull request
      |                                  |
      v                                  |
 PostgreSQL temporal                     |
 + migraciones ya fusionadas             |
      |                                  |
      |  se congela como imagen          |
      +-----------------+----------------+
                        |
        +---------------+---------------+-------------------+
        v                               v                   v
 copia observada                 copia sin observar   copia con filas inventadas
 filas, WAL, bloqueos            mismo resultado?     (si no había filas)
        |
        +--> script de vuelta atrás, probado en otra copia
        v
 informe (JSON) --> datos personales ocultos --> comentario
```

| Pieza | Tecnología | Por qué |
|---|---|---|
| Núcleo | Java 21 | Es donde viven Flyway y la mayoría de los proyectos que lo usan |
| Migraciones | Flyway de código abierto, 12 y 13 | La librería usa el del propio proyecto; la acción lleva el suyo, la 12.11.0 |
| Servidores | Testcontainers, Docker | Copias idénticas de un servidor congelado; no se puede apuntar a una base real |
| Autoría de cada cambio | Decodificación lógica del WAL | Es el registro que escribe PostgreSQL, no una interpretación del SQL |
| Pruebas del usuario | Extensión de JUnit 5 y 6 | Permite dejar fijado lo que debe hacer una migración |
| Publicación | GitHub Actions, Maven Central | Con firma, lista de componentes y atestación de origen |

# El mayor reto: mirar sin cambiar lo que se mira

Saber qué cambió es fácil: se comparan las tablas. Saber **qué sentencia** lo hizo, sin alterar el resultado, no lo es.

PostgreSQL puede contar cada cambio de fila a través de su registro de escritura. El método habitual, crear una
publicación, resultó inservible: con ella activa, PostgreSQL rechaza borrar o actualizar filas en tablas sin clave
primaria. De los casos escritos para probarlo, que sin observar funcionaban, hizo fallar 9 de 14 en PostgreSQL 15 a 17
y 10 de 16 en 18 y 19. Se eligió otro formato, `test_decoding`, que no necesita publicación: no rompió ninguno.

Aun así, el registro no lo cuenta todo:

- **Una tabla reescrita** cambia todos sus valores sin dejar una línea por fila. Se vuelve a leer entera y se emparejan
  las filas por su clave.
- **Las tablas sin clave** no dicen qué fila cambió. En la copia, y solo ahí, se les pide que lo registren todo.
- **Los nombres cambian a mitad de camino.** Dos tablas pueden intercambiar el suyo, así que se siguen por su
  identificador interno.

Por eso hay dos lecturas. La comparación de estados dice qué cambió. El registro dice quién lo hizo. Si las dos historias
no cuadran en una tabla, el informe da el cambio y dice que no sabe explicarlo. Y todo se ejecuta otra vez en una copia que
nadie observa: si termina distinta, también se dice.

## Fallos que no encontraron mis pruebas

La evaluación con proyectos reales y las migraciones al azar dieron con casos que las pruebas propias no tenían:

- **Vuelta atrás.** En la primera pasada solo se pudo deshacer en 570 de 606 migraciones. PostgreSQL no permite quitar un valor de un tipo
  enumerado, las vistas dependen unas de otras y una restricción no siempre se lee igual que se escribió. Tras
  resolverlo se deshacen las 614.
- **Filas inventadas.** Una columna de texto que en realidad guarda un identificador UUID hacía fallar la prueba. Ahora
  la herramienta aprende del error qué formato se esperaba y lo intenta de nuevo.
- **Una tabla vaciada en silencio.** Si `TRUNCATE` actúa sobre una tabla que la misma transacción ya ha reescrito, PostgreSQL
  la vacía sin cambiar de fichero ni mover los contadores. Si además es `UNLOGGED`, tampoco queda en el registro. Apareció en
  una de las 300 semillas de una tanda al azar, y ahora se detecta por el tamaño de la tabla.

# Resultados

## Con migraciones de otros proyectos

El 29 de diciembre de 2026 se pasaron todas las migraciones SQL versionadas de ocho proyectos públicos, cada una como si
fuera una pull request sobre las anteriores. Los ficheros se descargan de un commit fijo y no se copian. Entre ellos están
credhub y uaa, de Cloud Foundry; cwa-server, la aplicación alemana de alertas de contagio, y un servicio del Ministerio de
Justicia británico.

| Medida | Resultado |
|---|---:|
| Migraciones y sentencias | 614 y 2.364 |
| Vistas previas que terminaron | 614 |
| Tablas con filas cambiadas que coinciden con el lector independiente | 146 de 146 |
| Filas cambiadas atribuidas a su sentencia | 2.073 de 2.073 |
| Ejecuciones que acabaron igual sin observar | 614 de 614 |
| Vueltas atrás comprobadas | 614 de 614 |
| Migraciones que cambian filas, solo con los datos de los proyectos | 95 |
| Las mismas, sumando las filas inventadas | 140 |
| Migraciones con alguna sentencia que no encontró filas | 224 |

Hay que leerlo con cuidado por dos motivos. Las 95 migraciones que cambian filas son de un solo proyecto, el del ministerio:
los demás no llevan datos en sus migraciones. Y estos proyectos sirvieron para encontrar y corregir fallos, así que no son
una muestra que la herramienta no hubiera visto. Además, nueve migraciones escriben valores que cambian en cada ejecución,
como un identificador al azar, y no cuentan como diferencia.

Sobre los mismos ficheros, squawk avisa en 500 migraciones y eugene en 316. En 45 de las 95 que cambian filas no avisa
ninguna de las dos, y es lo normal: miran si la sentencia es peligrosa, no qué datos toca.

## Cuánto tarda

En el repositorio del proyecto, con dos migraciones nuevas, el paso completo tardó 12, 19 y 23 segundos en tres
ejecuciones. Con una sola, la del ejemplo, tardó 19, y el trabajo entero, 27. Incluye la descarga de la imagen de
PostgreSQL. El objetivo era quedar por debajo de un minuto.

En la evaluación depende de la máquina que asigne GitHub. En tres pasadas completas, cada vista previa tardó entre 7,1 y 8,0
segundos de mediana, y entre 11,5 y 24,0 en el percentil 95, con tres a la vez y el lector independiente trabajando en la
misma máquina. Lo que más pesa no es comparar filas, sino arrancar los servidores.

# Calidad y seguridad

- **101 pruebas automáticas** en PostgreSQL 15, 16, 17, 18 y 19, con Flyway 12 y 13, JUnit 5 y 6, y Java 21 y 25.
- **Migraciones al azar.** Cada cambio genera otras nuevas y compara el resultado con un lector que no comparte código. Una
  vez por semana se repite con más. Con el código definitivo coincidieron las 300 de la última
  tanda, en PostgreSQL 15 y en 18.
- **Todo lo que escribe el autor se trata como hostil.** Las migraciones corren sin superusuario, en un contenedor sin
  salida a internet y con límites de memoria y procesos. El texto que llega al comentario se escapa.
- **Las opciones se leen de la rama base**, para que una pull request no relaje sus propias reglas. Si la rama base aún no
  tiene ese fichero, se usa el de la pull request, el comentario lo dice y no se le permite quitar protecciones.
- **Los forks no reciben permisos.** Un flujo ejecuta sin ellos y otro, que no ejecuta nada de la pull request, comenta.
- **Análisis estático** con CodeQL para Java y para los flujos de GitHub Actions.
- **Origen verificable.** El programa que descarga la acción se comprueba con su huella SHA-256, que está en el propio
  repositorio.

# Limitaciones

- Enseña el efecto sobre las filas que se le dan. No conoce los datos de producción, su tamaño ni cuánto duraría allí un
  bloqueo.
- Si las tablas están vacías no puede probar nada. Las filas inventadas solo indican qué tipo de efecto cabe esperar.
- La vuelta atrás está comprobada con los datos de la vista previa, no con los de producción.
- Solo PostgreSQL 15 a 19 y Flyway de código abierto. La acción ejecuta SQL; las migraciones en Java van con la extensión
  de JUnit.
- No sigue objetos grandes, tablas foráneas ni efectos fuera de la base de datos.
- El contenedor no sale a internet, pero alcanza los puertos abiertos en la máquina que ejecuta Docker.
- Ocultar datos personales por su nombre o su forma es una ayuda, no una garantía.
- La evaluación usa proyectos públicos. No se ha medido en una empresa ni con bases de datos grandes.

# Qué haría con más tiempo

- Admitir Liquibase: el núcleo solo habla con Flyway en dos clases.
- Aprender la forma de los datos reales sin copiarlos, a partir de las estadísticas de PostgreSQL, para que las filas
  inventadas se parezcan más.
- Estimar la duración de un bloqueo según el tamaño de la tabla.
