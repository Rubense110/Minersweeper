# Continuación de la revisión de Minersweeper

La línea de trabajo parte de `origin/develop` y de la revisión de persistencia anterior. La regla de alcance está en `AGENTS.md` y en AgentVault. Las máquinas remotas de esta ronda fueron exclusivamente Colab CPU High-RAM.

## Resultados consolidados

### Digest científico BPMN

El campo `familiarity.structure_cache_key` contiene IDs de exportación. Cambia al exportar grafos isomorfos y estaba incluido en `result_sha256`. El digest nuevo excluye esa clave y conserva el resto de la familiaridad. El campo de caché permanece en el payload. `result_digest_policy` identifica `scientific-v2` para BPMN y `scientific-v1` para Petri. Los resultados persistidos antes del cambio conservan el hash que ya tenían.

En cuatro campañas reales de Sepsis BPMN, las dos ejecuciones de la referencia produjeron hashes crudos distintos. Las dos del candidato produjeron `a9697ace80a9212dc3abf5bcda2ec34ca9b45a0a6f43a18ccfb77b3d26bec8de` y la trayectoria científica coincidió en los cuatro casos. La prueba dirigida detecta que se vuelva a incluir la clave y verifica que cambiar un valor de familiaridad cambie el digest. Pasaron 279 pruebas de Python con PostgreSQL 16 y se detectaron los seis mutantes.

### Agrupación de variantes de Heuristics

Se compararon el remapeo in situ tras cerrar el mapa de variantes y un búfer temporal que conserva una copia solo para cada variante nueva. En Road Traffic, la segunda alternativa redujo las asignaciones de la construcción aislada aproximadamente de 10,93 a 2,39 MB y conservó los hashes de secuencias y frecuencias. El tiempo de descubrimiento del worker sobre Road Traffic subió de 2,64–2,73 a 3,10–4,08 s en la serie con búfer.

En una máquina Colab CPU, BPI 2017 dio 5,09–5,56 s de descubrimiento en base, 5,24–5,41 s con remapeo y 5,44–5,48 s con búfer. El RSS del búfer subió de 3.929.268–3.955.540 KiB a 3.967.376–4.135.548 KiB. Hubo 40 comparaciones independientes de respuestas o PNML en esa serie. Ambas alternativas quedan descartadas para producción.

### Carga XES

Un diccionario local y acotado para los literales del parser SAX conservó el digest del XES parseado en BPI 2012, BPI 2017 y Road Traffic, incluida la mutabilidad de atributos. En Colab CPU las dos cargas frías de BPI 2017 pasaron de 16,47 y 17,06 s a 16,02 y 16,57 s. En BPI 2012, una pareja mejoró de 2,81 a 2,68 s y otra subió de 2,68 a 2,73 s. El RSS de BPI 2012 también mostró mayor dispersión. Estos resultados corresponden solo al parser. Una segunda alternativa usa aritmética de calendario en vez de construir `LocalDate` en la ruta de timestamps fija.

### Exportación PNML

El primer prototipo entrega al serializador el mapa de IDs que ya generó el escritor. Así evita releer el documento mediante DOM. En siete solicitudes por brazo, la fase pasó de 138–188 a 34–52 ms en Sepsis y de 173–307 a 44–46 ms en BPI 2012. La implementación de integración elimina también el estado de exportación diferida. Mantiene la validación de IDs, caracteres XML y marcados. La validación de aplicación usa exactamente la misma revisión Python a ambos lados.

## Artefactos

- [Colab CPU y paridad Heuristics](/home/codexagent/projects/Minersweeper-review-evidence/colab-heuristics)
- [Colab CPU y paridad XES](/home/codexagent/projects/Minersweeper-review-evidence/colab-xes/results)
- [Plan de medición PNML integrada](/home/codexagent/projects/Minersweeper-review-evidence/pnml-export-ids/test-final.sh)
- [Pruebas y mutantes del digest BPMN](/home/codexagent/projects/Minersweeper-review-evidence/ci-evidence/digest)
