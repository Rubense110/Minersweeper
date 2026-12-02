# Continuación de la revisión de Minersweeper

La línea de trabajo parte de `origin/develop` en `d026466008656f664359753e03c3648716bea405` y de la revisión de persistencia anterior. La regla de alcance está en `AGENTS.md` y en AgentVault. Las máquinas remotas de esta ronda fueron exclusivamente Colab CPU High-RAM.

## Resultados consolidados

### Digest científico BPMN

El campo `familiarity.structure_cache_key` contiene IDs de exportación. Cambia al exportar grafos isomorfos y estaba incluido en `result_sha256`. El digest nuevo excluye esa clave y conserva el resto de la familiaridad. El campo de caché permanece en el payload. `result_digest_policy` identifica `scientific-v2` para BPMN y `scientific-v1` para Petri. Los resultados persistidos antes del cambio conservan el hash que ya tenían.

En cuatro campañas reales de Sepsis BPMN, las dos ejecuciones de la referencia produjeron hashes crudos distintos. Las dos del candidato produjeron `a9697ace80a9212dc3abf5bcda2ec34ca9b45a0a6f43a18ccfb77b3d26bec8de` y la trayectoria científica coincidió en los cuatro casos. La prueba dirigida detecta que se vuelva a incluir la clave y verifica que cambiar un valor de familiaridad cambie el digest. Pasaron 279 pruebas de Python con PostgreSQL 16 y se detectaron los seis mutantes.

### Agrupación de variantes de Heuristics

Se compararon el remapeo in situ tras cerrar el mapa de variantes y un búfer temporal que conserva una copia solo para cada variante nueva. En Road Traffic, la segunda alternativa redujo las asignaciones de la construcción aislada aproximadamente de 10,93 a 2,39 MB y conservó los hashes de secuencias y frecuencias. El tiempo de descubrimiento del worker sobre Road Traffic subió de 2,64–2,73 a 3,10–4,08 s en la serie con búfer.

En una máquina Colab CPU, BPI 2017 dio 5,09–5,56 s de descubrimiento en base, 5,24–5,41 s con remapeo y 5,44–5,48 s con búfer. El RSS del búfer subió de 3.929.268–3.955.540 KiB a 3.967.376–4.135.548 KiB. Hubo 40 comparaciones independientes de respuestas o PNML en esa serie. Ambas alternativas quedan descartadas para producción.

### Carga XES

Un diccionario local y acotado para los literales del parser SAX conservó el digest del XES parseado en BPI 2012, BPI 2017 y Road Traffic, incluida la mutabilidad de atributos. En Colab CPU las dos cargas frías de BPI 2017 pasaron de 16,47 y 17,06 s a 16,02 y 16,57 s. En BPI 2012, una pareja mejoró de 2,81 a 2,68 s y otra subió de 2,68 a 2,73 s. El RSS de BPI 2012 también mostró mayor dispersión. Estos resultados corresponden solo al parser. La alternativa de aritmética de calendario conservó ambos digests y pasó la prueba de timestamps. BPI 2012 bajó de 3,67–3,85 a 3,46–3,55 s y Road Traffic presentó 8,23–8,73 s frente a 8,18–8,52 s. Se conservan las dos propuestas como evidencia de fase.

### Exportación PNML

El primer prototipo entrega al serializador el mapa de IDs que ya generó el escritor. Así evita releer el documento mediante DOM. En siete solicitudes por brazo, la fase pasó de 138–188 a 34–52 ms en Sepsis y de 173–307 a 44–46 ms en BPI 2012. La implementación de integración elimina también el estado de exportación diferida. Mantiene la validación de IDs, caracteres XML y marcados. La validación de aplicación usa exactamente la misma revisión Python a ambos lados. Las 72 comparaciones PNML conservaron su estructura, pesos, etiquetas, invisibilidad, marcados y digest. La suite Java 8 con JaCoCo aprobó 181 casos y la ejecución con ProM y Colt aprobó 8. La primera pasada reveló una carrera del fixture al recorrer archivos temporales renombrados por el worker. El fixture ahora lee los marcadores desde el directorio de cada worker.

JaCoCo muestra que `PetriNetSemanticsSerializer` pasa de 74 ramas y 98 líneas a 12 ramas y 27 líneas. La variante final cubre 11 de esas 12 ramas. Las pruebas conservan la validación de transiciones invisibles, IDs y marcados, y el verificador externo contrasta sus efectos en la salida real.

| Experimento | Fase PNML base → integrada | Tiempo total base → integrado |
| --- | ---: | ---: |
| Sepsis · 12 intentos | 424 y 437 → 113 y 81 ms | 10,04 y 9,25 → 9,11 y 9,47 s |
| BPI 2012 · 24 intentos | 640 y 587 → 131 y 163 ms | 37,39 y 38,35 → 36,81 y 33,88 s |

En BPI 2012, las dos parejas redujeron también el pico conjunto, de 3.144 y 2.988 a 3.046 y 2.880 MiB. El tiempo total y la RAM tuvieron resultados mixtos en Sepsis.

### Inicialización de PM4Py

Dos evaluaciones BPMN podían observar `pm4py` en `sys.modules` antes de que terminara de importarse. El prototipo que leía el PNML desde memoria hizo visible un bloqueo de importación en una campaña real con dos workers. La corrección usa la señal que se activa bajo el lock al completar la importación. La prueba de dos hilos fuerza ese punto de intercalado y el mutante restaura la comprobación prematura.

Después de corregir la carrera, el PNML leído desde memoria y el leído desde disco devolvieron la misma trayectoria científica y el mismo digest oficial. El candidato en memoria subió el tiempo total de 10,35 y 10,49 s a 10,82 y 11,03 s. Se integró la corrección del importador. La suite ejecutó 280 pruebas con PostgreSQL 16 y detectó siete mutantes.

### Reutilización en descubrimiento

Se compararon dos formas de evitar trabajo en `ImprovedContinuousSemantics`. La primera reutiliza la traza representativa conservando el orden de entrada. La segunda prepara de antemano la vista de clases de evento. Las 40 comparaciones independientes conservaron la semántica. En BPI 2017, el descubrimiento dio 8,21 y 7,93 s en base, 8,34 y 8,28 s con reutilización de representantes y 7,78 y 8,06 s con clases precalculadas. La última variante también elevó el pico de RSS en esa serie. Ambas quedaron fuera. El comentario del minero refleja que el replay recorre todas las trazas originales para conservar las elecciones aleatorias con semilla fija.

En Inductive con ciclo de vida mixto se probó reutilizar tres multiconjuntos temporales entre trazas. Pasaron seis pruebas nativas y 24 comparaciones de resultados. El descubrimiento en Road Traffic subió de 3,23 y 3,36 s a 3,47 y 3,95 s. Se descartó la variante.

### Mapas de atributos XES

Los mapas directos con capacidad inicial 8 conservaron el digest de la salida parseada en BPI 2012 y 2017. La variante con capacidad 16 cambió el digest sensible al orden de atributos de BPI 2012. En la sonda Colab del parser, la capacidad 8 redujo la carga de BPI 2012 en ambas parejas. En la campaña real con ProM y PostgreSQL, BPI 2012 dio 25,06 y 22,05 s de referencia y 22,90 y 26,12 s con capacidad 8. El pico RSS de aplicación pasó de 1.538 y 1.549 MiB a 1.495 y 1.496 MiB. La carga fría del worker dio 4,36 y 4,04 s en base frente a 4,35 y 4,79 s. Las dos variantes quedan como prototipos.

### RAM de workers entre trabajos

La limpieza al terminar el trabajo evicta el XES, aunque el heap comprometido puede seguir en RAM. Reciclar el worker redujo la RAM en reposo a unos 130 MiB y elevó la latencia de la siguiente evaluación a 5,70 s. La recolección síncrona añadió aproximadamente 1,3 s a la respuesta de limpieza. La recolección explícita concurrente de G1 en Java 8 mantuvo aproximadamente 3,1 GiB en reposo en esta sonda.

La recolección explícita tras dos segundos de inactividad se probó en campañas con PostgreSQL y en el servicio de minería aislado. Las cifras de memoria en reposo corresponden al árbol JVM. El tiempo total corresponde a la campaña principal, con anterioridad a la sonda de reposo.

| Medición | Base | Limpieza diferida |
| --- | ---: | ---: |
| BPI 2012 · Aplicación · Tiempo total | 22,58 y 21,88 s | 24,28 y 26,37 s |
| BPI 2012 · RAM Java en reposo | 1.390 y 1.410 MiB | 234 y 243 MiB |
| BPI 2012 · Siguiente campaña Sepsis | 1,60 y 1,59 s | 1,99 y 1,80 s |
| BPI 2017 · ProM en Colab · RAM Java en reposo | 3.096 y 3.063 MiB | 520 y 517 MiB |
| BPI 2017 · Siguiente evaluación BPI 2012 | 3,05 y 3,31 s | 3,71 y 3,74 s |

Se conservaron los hashes de los dos logs en Colab y los digests de campaña y las 27 comparaciones de PNML en BPI 2012. La suite del prototipo ejecutó 187 pruebas Java con cuatro omisiones, más ocho pruebas reales con ProM y Colt. El pico de RSS durante la campaña siguió alrededor de 1,6 GiB. La regresión de latencia de la petición siguiente se repitió en local y Colab. El parche queda archivado.

### Eventos y cancelación tras el commit

- La publicación de progreso se realiza bajo el mismo lock que actualiza el contador. Una prueba intercalada reproduce la entrega 2, 1 si se separan ambas operaciones. En el cierre de una campaña se emiten el progreso final y `result_ready` antes del estado terminal que cierra SSE. En dos brazos reales base con Sepsis, ProM y PostgreSQL se perdió `result_ready`. En los dos candidatos, el stream entregó el resultado y el progreso final. Se conservó la trayectoria científica. Los tiempos de campaña fueron 10,30 y 10,33 s frente a 12,69 y 12,01 s. También aumentó la carga fría del JVM, ejecutado con el mismo JAR en los cuatro brazos. Estas son mediciones de una corrección de contrato y no sustentan una mejora de rendimiento.
- Un observador PostgreSQL independiente confirmó el commit y contó 1 experimento, 6 resultados, 2 snapshots, 12 miembros y 8 PNML en una campaña real de Sepsis. Se inyectó una pausa inmediatamente antes de borrar, tras solicitar la cancelación por HTTP. La referencia ya devolvía `cancelled` con las 29 filas aún presentes. La versión corregida seguía en `cancelling`. En ambos casos las cinco tablas terminaron vacías y SSE nunca emitió `result_ready` para el trabajo cancelado. Si el borrado falla, el candidato publica el error y marca el job `failed`.
- La suite final con PostgreSQL 16 ejecutó 283 pruebas. La cobertura de `manager_runtime.py` quedó en 82,22 % siguiendo líneas y ramas con coverage.py. Los diez mutantes detectados incluyen recuperar la carrera de progreso, cerrar el stream antes del resultado y anunciar la cancelación antes del borrado.

### Ensayo de Java 25

Se mantuvo el JAR de aplicación y se cambió el runtime. El primer intento falló al cargar XES por ausencia de JAXB. Con JAXB, Java 25 conservó la trayectoria y los PNML de BPI 2012 y redujo el pico de RSS, con una carga fría más lenta. OpenXES comprueba el segundo componente de `java.version` y la comprobación desactiva el camino rápido en Java 25. Una segunda variante lo habilitó.

| Medición | Java 8 | Java 25 con parser rápido |
| --- | ---: | ---: |
| BPI 2012 · Aplicación · Tiempo total | 21,81 y 21,08 s | 21,49 y 20,84 s |
| BPI 2012 · Aplicación · Pico RSS combinado | 1.590 y 1.557 MiB | 1.290 y 1.046 MiB |
| BPI 2012 y Sepsis · Dos jobs, heap de 1 GiB por worker · Pico RSS combinado | 1.485 y 1.508 MiB | 1.129 y 1.084 MiB |
| BPI 2017 · ProM en Colab · Evaluación fría | 26,23 y 25,63 s | 22,91 y 22,70 s |
| BPI 2017 · ProM en Colab · RAM Java en reposo | 3.152 y 3.105 MiB | 2.302 y 2.280 MiB |

Con G1 periódico concurrente y limpieza inmediata, la RAM en reposo de la variante Java 25 bajó a 901 y 941 MiB en BPI 2017. La petición siguiente pasó de 2,82 y 2,85 s a 3,08 y 2,89 s. La opción de G1 periódico requiere un runtime más reciente que el Java 8 de producción.

Las campañas sobre los XES originales conservaron la semántica y los digests observados. El cambio de runtime alteró fechas históricas y entradas no canónicas que el parser actual acepta. Por ejemplo, `1582-10-04T00:00:00Z` se desplazó un día. Un intento de reproducir el fallback pasó los cinco casos iniciales, pero frente a 619 entradas dirigidas alteró 191 resultados en Java 25. Quedan archivados el parche de despliegue y la prueba de compatibilidad. La rama sigue usando Java 8.

### Alternativas Java 8 en Colab CPU

Se mantuvo el código de aplicación y se cambiaron solo las opciones de G1. Reducir los ratios de heap libre a 10/30 y fijar un objetivo de pausa de 75 ms no redujo el pico ni la RAM en reposo de BPI 2017 frente a la dispersión de la base. El objetivo de 75 ms bajó la evaluación fría de 16,65 y 16,92 s a 16,41 y 16,39 s. Las evaluaciones frías, calientes y de seguimiento conservaron el digest. Las dos variantes de G1 hicieron más lenta la evaluación siguiente.

La fábrica con trazas respaldadas por ficheros de OpenXES conservó el número de trazas y eventos, aunque una mutación de atributo dejó de persistir al recuperar el evento. Su carga fría de BPI 2017 subió de 11,46 y 11,39 s a 29,94 y 27,78 s. El pico de RSS subió de 2.723–2.733 a 2.813–2.860 MiB. En BPI 2012, la carga dio 2,03 y 1,95 s en base frente a 4,09 y 4,05 s con la fábrica alternativa. Se descartó la fábrica y se conservaron los hashes, los logs de swap y la prueba de mutabilidad.

### Conjunto integrado frente a develop

Las siguientes parejas usan Java 8, los XES originales y dos workers. BPI 2012 usa 24 intentos y un límite de aplicación de 6 GiB. Sepsis BPMN usa 12 intentos y un límite de 4 GiB. El pico conjunto incluye el cgroup de PostgreSQL y el de aplicación.

| Medición | BPI 2012 · Referencia → integrado | Sepsis BPMN · Referencia → integrado |
| --- | ---: | ---: |
| Tiempo de aplicación | 32,65 y 34,22 → 32,47 y 32,69 s | 11,42 y 10,86 → 11,17 y 11,07 s |
| Fase PNML | 460 y 485 → 101 y 122 ms | 429 y 431 → 116 y 94 ms |
| Guardado PostgreSQL | 201 y 216 → 156 y 132 ms | 247 y 228 → 162 y 140 ms |
| Pico conjunto | 2.491 y 2.548 → 2.457 y 2.662 MiB | 806 y 817 → 851 y 843 MiB |

Las 63 comparaciones independientes de PNML dieron paridad estricta. Coincidieron intentos, snapshots normalizados, Pareto, métricas y errores. Sepsis conservó cuatro rechazos de conversión de BPMN por arcos ponderados o un marcado inicial distinto de un token. Los hashes de resultado de las dos repeticiones de referencia fueron distintos. El candidato devolvió `a9697ace80a9212dc3abf5bcda2ec34ca9b45a0a6f43a18ccfb77b3d26bec8de` en ambas.

### Firma de entradas Python

Se reutiliza `hashlib.file_digest` de Python 3.12 para los XES y el código del optimizador. Se conservan el orden y la separación de rutas en el digest del código. En seis repeticiones por variante, el pico de asignaciones Python de la fase pasó de 2.102.830 a 268.153 bytes. La alternativa con un búfer manual de 1 MiB usó 1.054.377 bytes y fue algo más rápida en BPI 2017. Las medianas de BPI 2017 fueron 2,57 s con la lectura original, 2,45 s con `file_digest` y 2,38 s con el búfer manual. Todas produjeron el mismo SHA. La alternativa integrada usa la biblioteca estándar y elimina dos bucles de lectura.

Las 27 comparaciones PNML y los digests científicos coincidieron en la campaña de aplicación BPI 2012. El pico RSS osciló entre 1.540 y 1.572 MiB en base y 1.537 y 1.558 MiB en candidato. La mejora de asignaciones se atribuye a la fase de hash. Tras este cambio, la suite Python con PostgreSQL 16 ejecutó 284 pruebas y detectó once mutantes.

### Umbral del filtro de variantes

El lector por callbacks de ElementTree cuenta las secuencias de eventos sin construir elementos XML. En 20 muestras aisladas, todos los lectores devolvieron 27 para BPI 2012 y 4 para BPI 2017. Expat directo ahorraba una cantidad similar de RAM, pero fue más lento que los callbacks en las dos parejas de cada XES. Combinar el contador y SHA en la misma lectura también conservó el resultado, aunque acopla dos operaciones cuyos callers pueden omitir una de ellas.

| Fase aislada | `iterparse` | Callbacks |
| --- | ---: | ---: |
| BPI 2012 · tiempo | 5,95 y 6,36 s | 4,55 y 4,84 s |
| BPI 2012 · pico RSS Python | 45,3 y 45,1 MiB | 34,9 y 34,7 MiB |
| BPI 2017 · tiempo | 36,94 y 37,91 s | 32,26 y 32,47 s |
| BPI 2017 · pico RSS Python | 145,9 y 145,8 MiB | 75,9 y 75,9 MiB |

La campaña BPI 2012 alternó la rama integrada anterior y el lector candidato con Java 8, un worker, 12 intentos, población 6, semilla 101, 4 GiB de cgroup y 2 GiB de heap. El verificador confirmó 27 comparaciones estrictas de PNML, mismos intentos, snapshots y Pareto, y ningún cambio en los digests.

| Aplicación | Referencia | Callbacks |
| --- | ---: | ---: |
| Tiempo | 22,06 y 22,60 s | 20,05 y 19,66 s |
| CPU Python | 9,22 y 9,32 s | 7,16 y 7,41 s |
| Pico RSS Python | 194,8 y 194,5 MiB | 185,6 y 185,0 MiB |
| Tiempo acumulado del umbral | 6,68 y 6,84 s | 4,62 y 4,86 s |
| Pico sincronizado de los cgroups de aplicación y PostgreSQL | 1.588 y 1.678 MiB | 1.702 y 1.653 MiB |

La mediana de tiempo de aplicación bajó un 11,1 %. El pico conjunto subió en la primera pareja y bajó en la segunda. Las pruebas del lector cubren el orden de los eventos, los atributos anidados, la última etiqueta directa y el rechazo de XES truncados. La suite ejecutó 286 pruebas con PostgreSQL 16 y detectó 13 mutantes, incluidos dos del lector.

Con dos workers, 24 intentos y 4 GiB, el conjunto con el nuevo lector conservó otras 39 comparaciones PNML y los digests frente a `origin/develop` (`d026466008656f664359753e03c3648716bea405`). Los tiempos fueron 30,86 y 31,45 s en la referencia y 27,58 y 28,43 s en el conjunto. El pico conjunto fue de 2.040 y 2.281 MiB frente a 2.299 y 2.201 MiB. El tiempo de guardado pasó de 262 y 196 ms a 178 y 181 ms.

### Identidad del XES en la caché del umbral

Dos trabajos con nombres distintos, la misma semilla y bytes Sepsis idénticos generaban trayectorias distintas si uno reutilizaba una ruta que antes apuntaba al XES BPI 2013 de problemas abiertos. El digest de entrada de los dos trabajos era correcto. En el primer intento, el umbral efectivo fue 74 con la ruta reutilizada y 68 con la ruta nueva.

La caché ahora distingue dispositivo, inodo, tamaño, mtime y ctime. En un fallo de caché, se comprueba la identidad del descriptor antes y después de leer. Con el cambio, los 12 intentos, los miembros de los snapshots, el digest del resultado y los nueve PNML coincidieron con el control. La sonda repitió las ejecuciones en la misma JVM, sin reiniciar Python, ProM ni PostgreSQL. Las pruebas también cubren reemplazos con tamaño y mtime iguales, ficheros que aparecen después de una consulta y reemplazos por XML inválido.

La alternativa por SHA, usando el hash que la API ya calcula al empezar, también invalidó correctamente los casos medidos. Usar la identidad del fichero da la misma corrección entre trabajos a los callers directos que reciben una ruta. En BPI 2012, ambos enfoques reutilizaron el resultado del primer trabajo con una consulta caliente de menos de 0,04 ms, además de la lectura de procedencia ya existente. La reparación caliente pasó de unos 6 a 28,5 µs por llamada en el benchmark aislado. La prueba cubre el reemplazo entre trabajos. Para garantizar la procedencia durante un trabajo se necesita vincular Python y ProM a una entrada estable.

## Identidad de trabajos en ProM

La limpieza de ProM retira el identificador de ejecución y rechaza peticiones posteriores para esa identidad. Cuando la API enviaba `execution_name` como identificador, un segundo trabajo con el mismo nombre terminaba cancelado en una JVM caliente. El candidato envía el UUID que ya identifica el trabajo en PostgreSQL para evaluar, recuperar artefactos, cancelar y limpiar. La API y el histórico conservan el nombre visible. El lector inyectado para recuperar experimentos offline sigue consultando los artefactos por su nombre original.

Con ProM y PostgreSQL 16, los cuatro trabajos secuenciales terminaron en la misma JVM. El trabajo con nombre repetido igualó al control en los 12 intentos, todos los miembros de los snapshots, el digest científico y nueve PNML. La sonda concurrente observó dos workers ocupados por trabajos con el mismo nombre en BPI 2012. Al cancelar uno, sus cinco tablas quedaron vacías y el otro terminó con 29 filas entre el experimento, las soluciones, los snapshots y los artefactos. Pasaron 288 pruebas de Python y 14 mutantes.

- [Control anterior con el segundo trabajo cancelado](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/candidate.log)
- [Paridad secuencial](</home/codexagent/projects/Minersweeper-review-evidence/strict-jobidentity-retry-Sepsis Cases - Event Log-petri-101-0-api-job-identity/scientific-comparison.json>)
- [Cancelación concurrente](/home/codexagent/projects/Minersweeper-review-evidence/strict-jobidentity-concurrent-BPI_Challenge_2012-petri-101-0-api-job-identity/concurrent-cancellation.json)
- [Pruebas con PostgreSQL 16](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/python-ci/api-job-identity)

## Limpieza de generaciones ProM

Cada worker registra los experimentos que alcanzaron su generación. La orden de limpieza se envía solo a esas generaciones y también borra su directorio de staging. Terminar una generación descarta su cola. El coordinador conserva la marca de cierre para seguir rechazando reintentos tardíos. El almacén rechaza los nombres reservados `.` y `..` antes de resolver el directorio de un experimento.

Con 64 limpiezas de identidades que nunca llegaron al worker, Sepsis pasó de 2,64 y 2,66 s a 1,79 y 1,94 s en el siguiente trabajo. Las cuatro repeticiones dieron el mismo digest científico. El candidato retiró el directorio temporal del trabajo anterior al reutilizar la JVM. En el control ordinario BPI 2012 de dos workers y 4 GiB, los tiempos fueron 25,04 y 24,21 s frente a 24,66 y 24,06 s. Las 27 comparaciones PNML y los digests coincidieron. El último par de medidas da una referencia de no regresión para esta carga.

- [Sonda con identidades sin evaluar](/home/codexagent/projects/Minersweeper-review-evidence/worker-cleanup/abba.log)
- [Control ordinario y paridad](/home/codexagent/projects/Minersweeper-review-evidence/worker-cleanup/ordinary-compare.jsonl)
- [JaCoCo](/home/codexagent/projects/Minersweeper-review-evidence/worker-cleanup/jacoco-final.log) y [prueba de regresión contra el JAR anterior](/home/codexagent/projects/Minersweeper-review-evidence/worker-cleanup/regressions-against-prior-jar.log)

## Procedencia del XES durante un trabajo

La sonda reemplaza el XES después de que Python calcula el SHA y antes de la primera carga de ProM. En la versión anterior, el trabajo terminó con el SHA original y cinco modelos con el mismo digest que el control del reemplazo. La corrección calcula el SHA y el mínimo de variantes a partir del mismo flujo en Python, usa esos límites al decodificar y exige a ProM que verifique los bytes que entrega a OpenXES. Una JVM con el XLog ya verificado puede conservar esa versión. Una carga fría con bytes distintos falla antes de publicar el artefacto.

La API exige la capacidad de verificación anunciada por ProM cuando dispone de un perfil local del XES. Los clientes directos de ProM pueden seguir omitiendo el SHA. Los trabajos cuya ruta solo es legible por el servicio remoto conservan el modo previo sin un SHA local. Para una actualización por etapas, ProM admite primero a los clientes existentes. Un snapshot escribible entre servicios permitiría continuar después de perder la ruta original, con coste de copia y nuevas tareas de limpieza. Las comprobaciones de metadatos de fichero por sí solas dejan abierta la discrepancia entre montajes.

Con ProM y PostgreSQL 16, la sustitución antes de la carga produjo `REPRODUCIBILITY_XES_MISMATCH`, dejó vacías las cinco tablas de resultados y cerró SSE con error. El trabajo siguiente terminó con el SHA y el contenido del XES reemplazado. La prueba de JVM caliente además conservó el resultado del trabajo repetido, incluidos 18 PNML comparados estrictamente.

La variante con canal de Java conservó 51 comparaciones PNML, la trayectoria y los digests. Con dos workers y 4 GiB, BPI 2012 pasó de 24,12 a 25,27 s de mediana y Sepsis BPMN de 10,44 a 10,43 s. Los picos conjuntos de RSS observados para BPI 2012 bajaron en las dos parejas, de 2.018 y 2.002 a 1.826 y 1.815 MiB. En la sonda de lectura de Colab CPU, medimos 1,82 s sin verificación, 2,03 s con canal y 2,08 s con FileInputStream, con 13.087 trazas y 262.200 eventos en todos los brazos. El runtime fue liberado.

- [Reemplazo reproducido en la versión anterior](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/replaced-during-job.log) y [resultado con verificación](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/replaced-verified-fd.log)
- [Comparación BPI 2012](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/bpi-compare.jsonl) y [comparación Sepsis BPMN](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/bpmn-compare.jsonl)
- [Mediciones Colab CPU](/home/codexagent/projects/Minersweeper-review-evidence/colab-verified-xes/remote.jsonl)

La variante FileInputStream es la que valida la última suite con Java 8. JaCoCo registró 188 casos y cuatro omisiones, y pasaron los ocho casos con ProM y Colt. El mutante que acepta el SHA incorrecto falló en la prueba de recarga. Pasaron 290 casos de Python con PostgreSQL 16 y los 16 mutantes fueron detectados. [Suite Java y mutante](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/verified-java) · [Suite Python](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/python-ci/verified-xes-final/suite.log) · [Mutantes Python](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/python-ci/verified-xes-mutants/mutations.json)

La comparación final ABBA de todo el conjunto con `origin/develop` (`d026466008656f664359753e03c3648716bea405`) usó dos workers y 4 GiB. BPI 2012 bajó de 26,27 a 25,02 s de mediana y Sepsis BPMN de 10,76 a 10,31 s. El pico RSS simultáneo de Java y Python bajó en las cuatro parejas. Coincidieron 51 PNML, la trayectoria y los snapshots normalizados. El digest BPMN de la base volvió a variar entre ejecuciones y el integrado fue estable. [Comparación final BPI 2012](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/final-bpi-compare.jsonl) · [Comparación final Sepsis BPMN](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/final-bpmn-compare.jsonl)

La sonda siguiente confirmó un defecto independiente del SHA. Con 100 trazas, el filtro actual selecciona 0 cuando el umbral coincide con la frecuencia dominante de 29, 57 o 58. Subir el mínimo un punto incluye la variante íntegra en los tres casos. El barrido de 500.500 pares de frecuencias hasta 1.000 trazas encontró 49 mínimos que quedan cortos. Ajustar este límite modifica el espacio de búsqueda y requiere una comparación propia con semillas fijas. [Sonda Java 8](/home/codexagent/projects/Minersweeper-review-evidence/variant-bounds/quota-java8.log) · [Barrido](/home/codexagent/projects/Minersweeper-review-evidence/variant-bounds/quota-edges.json)

## Mínimo del filtro de variantes

Python calcula primero el entero mínimo con aritmética exacta. Si la cuota de Java 8 queda por debajo de la frecuencia dominante al multiplicar por el porcentaje, sube el mínimo un punto. Java conserva la misma cuota del filtro. El oráculo Java 8 y Python coincidieron en los 500.500 pares de frecuencia y tamaño comprobados. [Oráculo y resultado](/home/codexagent/projects/Minersweeper-review-evidence/quota-check/oracle-parity.txt)

Las campañas ABBA con ProM y PostgreSQL 16 usaron las semillas 2795 y 2137. En cada entrada afectada, el primer intento pasó del fallo por log vacío a un PNML persistido. Los umbrales 29, 57 y 58 pasaron a 30, 58 y 59. Las trayectorias posteriores pueden cambiar porque el optimizador recibe una evaluación válida en ese primer intento. Las 291 pruebas Python pasaron y sus 17 mutantes fueron detectados. [Campañas y comparador](/home/codexagent/projects/Minersweeper-review-evidence/quota-check) · [Pruebas con PostgreSQL 16](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/python-ci/quota-candidate)

Cambiaron 2, 5 y 5 intentos de 12 en las tres entradas afectadas. Coincidieron las métricas y los PNML de las 24 configuraciones comunes, incluido el control con 60 trazas dominantes, cuya trayectoria completa se mantuvo. Las repeticiones y el control dieron 71 PNML exactos y dos coincidencias tras normalizar los ordinales invisibles de Split, una por versión sobre la entrada de 29 trazas dominantes. El ABBA de Sepsis con la semilla 101 conservó otras 27 comparaciones PNML exactas y todos los digests. [Comparación de las semillas](/home/codexagent/projects/Minersweeper-review-evidence/quota-check/seed-comparison.jsonl) · [Control Sepsis](/home/codexagent/projects/Minersweeper-review-evidence/quota-check/sepsis-comparison.jsonl)

## Memoria tras cerrar trabajos de ProM

El coordinador rechaza peticiones tardías antes de enviarlas a un worker. Cada worker procesa comandos en serie y espera a que termine el hilo de cancelación antes de aceptar el siguiente. Al terminar la limpieza, el registro del worker ahora libera su copia del cierre. El coordinador y el evaluador directo conservan la protección previa.

La sonda de Java 8 mide heap vivo después de GC con 500.000 cierres sintéticos y UUID distintos. El registro que guarda todos los cierres retuvo 76,7 MiB adicionales en ambas repeticiones. El registro del worker quedó en 0,25 MiB. El coordinador por sí solo retuvo 72,9 MiB. Estas cifras miden el estado de cierre aislado. La prueba vuelve a enviar el primer identificador al coordinador y confirma que sigue rechazándolo.

En Sepsis con dos workers, ProM y PostgreSQL 16, las 27 comparaciones PNML, la trayectoria y los digests coincidieron. Las muestras de aplicación registraron menos tiempo y RSS en los dos brazos candidatos. La primera referencia se solapó con la suite Java, y una campaña corta no aísla el efecto de acumular cierres. El ahorro atribuible al cambio es el del heap del registro. La suite Java ejecutó 189 casos con cuatro omisiones y pasaron los ocho casos con ProM y Colt. El mutante que conserva la copia en el worker falló en la prueba prevista.

- [Sonda y comandos](/home/codexagent/projects/Minersweeper-review-evidence/coordinator-retention/run-heap.sh), [muestras del heap](/home/codexagent/projects/Minersweeper-review-evidence/coordinator-retention/worker-retention.csv), [paridad Sepsis](/home/codexagent/projects/Minersweeper-review-evidence/coordinator-retention/sepsis-comparison.jsonl) y [mutante](/home/codexagent/projects/Minersweeper-review-evidence/coordinator-retention/mutant.log)

## Artefactos

- [Colab CPU y paridad Heuristics](/home/codexagent/projects/Minersweeper-review-evidence/colab-heuristics)
- [Colab CPU y paridad XES](/home/codexagent/projects/Minersweeper-review-evidence/colab-xes/results)
- [Plan de medición PNML integrada](/home/codexagent/projects/Minersweeper-review-evidence/pnml-export-ids/test-final.sh)
- [Pruebas y mutantes del digest BPMN](/home/codexagent/projects/Minersweeper-review-evidence/ci-evidence/digest)
- [Carrera de PM4Py y variante de lectura en memoria](/home/codexagent/projects/Minersweeper-review-evidence/pm4py-memory)
- [Pruebas, ramas y mutación de PM4Py](/home/codexagent/projects/Minersweeper-review-evidence/ci-evidence/pm4pyloader)
- [Sondas de replay de Heuristics en Colab](/home/codexagent/projects/Minersweeper-review-evidence/colab-heuristics-replay/results) y [reutilización en Inductive](/home/codexagent/projects/Minersweeper-review-evidence/inductive-lifecycle)
- [Carga de mapas XES en Colab](/home/codexagent/projects/Minersweeper-review-evidence/colab-xes-maps/results) y [campaña BPI 2012](/home/codexagent/projects/Minersweeper-review-evidence/xesmapbpi.log)
- [Parche y JaCoCo de limpieza diferida](/home/codexagent/projects/Minersweeper-review-evidence/worker-retention-final), [campañas completas](/home/codexagent/projects/Minersweeper-review-evidence/retentionfinal.log) y [reposo en Colab](/home/codexagent/projects/Minersweeper-review-evidence/colab-retention-final/results)
- [Campañas HTTP de SSE](/home/codexagent/projects/Minersweeper-review-evidence/sse.log), [pausa real tras commit PostgreSQL](/home/codexagent/projects/Minersweeper-review-evidence/cancel-terminal/real-api.log) y [suite con coverage.py y mutantes](/home/codexagent/projects/Minersweeper-review-evidence/ci-evidence/cancel-terminal)
- [Java 25 y fallback de fechas](/home/codexagent/projects/Minersweeper-review-evidence/jdk25fast), [concurrencia con RAM limitada](/home/codexagent/projects/Minersweeper-review-evidence/jdk25parallel.log) y [G1 en Colab](/home/codexagent/projects/Minersweeper-review-evidence/colab-jdk25-fast/results)
- [BPI 2012 integrado](/home/codexagent/projects/Minersweeper-review-evidence/consolidatedbpi.log), [Sepsis BPMN integrado](/home/codexagent/projects/Minersweeper-review-evidence/consolidatedbpmn.log), [paridad por campaña](/home/codexagent/projects/Minersweeper-review-evidence/parity-consolidated.jsonl) y [muestras de pico conjunto](/home/codexagent/projects/Minersweeper-review-evidence/cgroup-consolidated.jsonl)
- [Opciones G1 de Java 8 y logs de GC](/home/codexagent/projects/Minersweeper-review-evidence/colab-g1-java8/results), [fábrica de XES con ficheros](/home/codexagent/projects/Minersweeper-review-evidence/colab-xes-buffered/results)
- [Lectura de procedencia Python](/home/codexagent/projects/Minersweeper-review-evidence/python-provenance/phase.jsonl), [campaña BPI 2012](/home/codexagent/projects/Minersweeper-review-evidence/provenanceapp.log) y [suite final Python](/home/codexagent/projects/Minersweeper-review-evidence/ci-evidence/provenance)
- [Sonda y muestras del lector XES](/home/codexagent/projects/Minersweeper-review-evidence/variant-bounds/phase.jsonl), [campaña BPI 2012](/home/codexagent/projects/Minersweeper-review-evidence/varianttargetapp.log), [paridad PNML](/home/codexagent/projects/Minersweeper-review-evidence/variant-bounds/strict-compare.jsonl) y [suite con PostgreSQL 16](/home/codexagent/projects/Minersweeper-review-evidence/variant-bounds/python-ci/varianttarget)
- [Comparación con develop](/home/codexagent/projects/Minersweeper-review-evidence/variant-bounds/consolidated-compare.jsonl), [mediciones de caché](/home/codexagent/projects/Minersweeper-review-evidence/variant-bounds/cache-timing.jsonl) y [sonda de identidad con ProM y PostgreSQL](/home/codexagent/projects/Minersweeper-review-evidence/log-identity/probe.py)

## Repetición de campañas

Ejecutar en el directorio de evidencia, con las entradas originales y los JAR identificados en el [README de reproducción](/home/codexagent/projects/Minersweeper-review-evidence/README.md).

```bash
REVIEW_MEMORY=4g REVIEW_HEAP=2g ./run-campaign.sh --tag repeat-retention \
  --log BPI_Challenge_2012.xes --workers 1 --seed 101 --evaluations 12 --population 6 \
  --order exportfinal reclaimfinal reclaimfinal exportfinal --idle-probe

REVIEW_MEMORY=4g REVIEW_HEAP=1g ./run-campaign.sh --tag repeat-sse \
  --log 'Sepsis Cases - Event Log.xes' --workers 2 --seed 20261126 --evaluations 12 --population 6 \
  --order ssebase ssecandidate ssecandidate ssebase --capture-sse

REVIEW_MEMORY=4g REVIEW_HEAP=1g ./run-campaign.sh --tag repeat-cancelpg \
  --log 'Sepsis Cases - Event Log.xes' --workers 2 --seed 20261126 --evaluations 12 --population 6 \
  --order ssecandidate cancelcandidate --probe-postgres-cancel

REVIEW_MEMORY=6g REVIEW_HEAP=2g ./run-campaign.sh --tag repeat-consolidatedbpi \
  --log BPI_Challenge_2012.xes --workers 2 --seed 101 --evaluations 24 --population 6 \
  --order baseline fullfinal fullfinal baseline

REVIEW_MEMORY=4g REVIEW_HEAP=1g ./run-campaign.sh --tag repeat-consolidatedbpmn \
  --log 'Sepsis Cases - Event Log.xes' --mode yinyang_bpmn --workers 2 --seed 20261126 \
  --evaluations 12 --population 6 --order baseline fullfinal fullfinal baseline

REVIEW_MEMORY=4g REVIEW_HEAP=2g ./run-campaign.sh --tag repeat-varianttarget \
  --log BPI_Challenge_2012.xes --workers 1 --seed 101 --evaluations 12 --population 6 \
  --order provenance varianttarget varianttarget provenance --profile-variant-bounds

REVIEW_MEMORY=4g REVIEW_HEAP=1g ./run-campaign.sh --tag repeat-worker-cleanup \
  --log 'Sepsis Cases - Event Log.xes' --workers 1 --seed 101 --evaluations 12 --population 6 \
  --order api-job-identity worker-cleanup worker-cleanup api-job-identity --probe-worker-cleanup

REVIEW_MEMORY=4g REVIEW_HEAP=1g ./run-campaign.sh --tag repeat-xes-replacement \
  --log 'Sepsis Cases - Event Log.xes' --workers 1 --seed 101 --evaluations 12 --population 6 \
  --order worker-cleanup verified-xes-fd --probe-replaced-during-job

REVIEW_MEMORY=4g REVIEW_HEAP=1g ./run-campaign.sh --tag repeat-runtime-final-bpi \
  --log BPI_Challenge_2012.xes --workers 2 --seed 101 --evaluations 12 --population 6 \
  --order baseline verified-xes-fd verified-xes-fd baseline

REVIEW_MEMORY=4g REVIEW_HEAP=1g ./run-campaign.sh --tag repeat-runtime-final-bpmn \
  --log 'Sepsis Cases - Event Log.xes' --mode yinyang_bpmn --workers 2 --seed 20261126 \
  --evaluations 12 --population 6 --order baseline verified-xes-fd verified-xes-fd baseline

while read -r fixture seed; do
  REVIEW_LOGS="$PWD/quota-check/logs" REVIEW_MEMORY=4g REVIEW_HEAP=1g \
    ./run-campaign.sh --tag repeat-quota --log "$fixture" --workers 1 --seed "$seed" \
    --evaluations 12 --population 6 --order verified-xes-fd quota-candidate quota-candidate verified-xes-fd
done < quota-check/seeds.txt

docker run --rm --pull=never -v "$PWD:/evidence:ro" -e PYTHONPATH=/evidence \
  --entrypoint python rubjimjim/minersweeper-optimization:develop \
  /evidence/quota-check/compare-seeds.py repeat-quota

REVIEW_MEMORY=4g REVIEW_HEAP=1g ./run-campaign.sh --tag repeat-quota-sepsis \
  --log 'Sepsis Cases - Event Log.xes' --workers 2 --seed 101 --evaluations 12 --population 6 \
  --order verified-xes-fd quota-candidate quota-candidate verified-xes-fd
```
