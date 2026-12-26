# Así aprenderás · TMDB TV 276161 · S1E1

## Incidente del 25/12/2026

Según el resumen de `1log_cel_2.txt`, Prisma en el Xiaomi 2311DRK48G terminó
con cero enlaces a los 8004 ms. DoramasLatinoX y FlixLatam ya habían elegido
S1E1. La versión 3 compartía 8 s entre búsqueda, ficha y extracción, con otro
corte de 8 s en el recolector. Las cancelaciones son compatibles con ese corte.
El error de descifrado es independiente.

DoramasLatinoX y Kimera son extensiones externas. El error
`Failed to decrypt with all IVs` se registró en
`DoramasLatinoXExtractor.getUrl(Extractorlar.kt:42)`. Según el reporte,
la extensión continuó hasta un embed de abyssplayer.com. FlixLatam encontró
vidhigh-player.com y voe.sx. Un embed encontrado no garantiza un vídeo reproducible.

CatalogCore invoca una vez `loadLinks` por candidato. Los embeds, sus payloads y
las excepciones capturadas dentro del extractor son privados de la extensión.
Mientras la llamada siga activa, se aceptan los enlaces que devuelva, incluidos
los de un segundo embed. Si la extensión propaga una excepción, esa llamada
termina. CatalogCore conserva los enlaces ya recibidos, puede intentar otro
candidato y mantiene a los demás proveedores en marcha. No puede reanudar
el bucle interno del extractor ni confirmar qué embed produjo un enlace.

## Comprobación en el móvil

1. Instalar CatalogoDoramas v7 y reiniciar Prisma. Conservar la selección manual
   de fuentes. Revisar las líneas `Externo excluido` para identificar los bloqueos.
2. Iniciar la captura desde PowerShell con el móvil conectado por ADB.
   El comando usa la página de códigos UTF-8 de la consola.

   ```powershell
   [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
   adb logcat -v threadtime -T 1 "CatalogCore:D" "*:S" |
       Tee-Object -FilePath .\doramas-v7.log
   ```

3. Abrir *Así aprenderás* en Catálogo Doramas, pulsar S1E1 y dejar la pantalla
   abierta hasta `S1E1 FIN`. Parar con Ctrl+C. Comprobar que el vídeo es el correcto.
4. Revisar `item=276161`, `encontrado=true` y `fase=loadLinks` con `inicioMs`.
   El primer intento de extracción debe mostrar `margenMs=10000`. Los tiempos
   `searchLoadMs` y `loadLinksMs` se acumulan por proveedor entre candidatos.
   Los límites son 8000 ms y 10000 ms respectivamente, con 2500 ms por
   sobrecarga de búsqueda. Los proveedores trabajan en paralelo.
5. Revisar `enlace=`, `emitido`, `fin=`, `limite=` y `enlacesUnicos=`.
   El primer enlace limpio se entrega en lotes de 250 ms e inicia una gracia
   máxima de 2500 ms para los demás proveedores. Si todos terminan antes, se
   cierra inmediatamente. Las fuentes en español omiten consultas no latinas.
6. Para identificar embeds, correlacionar por hora con los logs propios de cada
   extensión en Logcat de Android Studio, filtrando por `package:com.prisma.stream`.
   El filtro de CatalogCore por sí solo no muestra esos eventos. Evitar compartir
   URL completas, cabeceras, tokens o payloads. Si aparece `cancelado` antes del
   plazo, comprobar si Prisma canceló la reproducción o el proveedor canceló su tarea.

## De nueve a seis · TMDB TV 310209 · S1E5

Filtrar por `id=310209` y `S1E5`. Si Cuevana devuelve un título exacto como
película, buscar `verificar_tipo=load`. Una ficha Movie debe producir
`descartado=tipo`. Una ficha de serie debe superar además la comprobación del
episodio. Para Kimera, tras un `NotImplementedError` de la búsqueda simple,
las siguientes consultas deben indicar `omitido=no_implementado_sesion`.
Comparar `emitido orden=1`, `graciaMs=2500` y `S1E5 FIN` mediante `intento`.

## Interpretación de las trazas

Agrupar por `intento` y nombre entre corchetes. Cada llamada a `search`, `load`
y `loadLinks` registra `inicioMs` y `finMs` en tiempo Unix, con `duracionMs`
calculada mediante reloj monotónico. Si el proveedor bloquea un hilo, el cierre
por timeout marca el instante en que el catálogo deja de esperar.

Para comparar Kimera entre Doramas y Películas, revisar `query`, `modo`, `pagina`,
`tipoObjetivo`, `score` y el tipo devuelto. El tipo objetivo se valida localmente.
El SDK recibe el texto y, en la búsqueda paginada, el número de página.

`claseP2P` identifica el enlace sin mostrar su URL. Los totales de `fin=`
cuentan entregas por proveedor antes de deduplicar. `enlacesUnicos` cuenta los
enlaces finales. Ningún enlace se descarta por su clasificación P2P.

`indicio` señala texto de verificación en los datos de un enlace o excepción.
Cuando aparezca una verificación, anotar la hora y compararla con las fases
activas y el registro de Prisma. La coincidencia temporal por sí sola no identifica
al responsable si hay varias llamadas en paralelo.
