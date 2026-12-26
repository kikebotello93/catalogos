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

1. Instalar CatalogoDoramas v4 y reiniciar Prisma. Permitir DoramasLatinoX,
   DoramasYT, FlixLatam y Kimera en el catálogo.
2. Iniciar la captura desde PowerShell con el móvil conectado por ADB.
   El comando usa la página de códigos UTF-8 de la consola.

   ```powershell
   [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
   adb logcat -v threadtime -T 1 "CatalogCore:D" "*:S" |
       Tee-Object -FilePath .\doramas-276161-v4.log
   ```

3. Abrir *Así aprenderás* en Catálogo Doramas, pulsar S1E1 y dejar la pantalla
   abierta hasta `S1E1 FIN`. Parar con Ctrl+C. Comprobar que el vídeo es el correcto.
4. Revisar `item=276161`, `encontrado=true` e `inicio=loadLinks`.
   El primer intento de extracción debe mostrar `margenMs=18000`. Los tiempos
   `searchLoadMs` y `loadLinksMs` se acumulan por proveedor entre candidatos.
   Los límites son 8000 ms y 18000 ms respectivamente, con 2500 ms por
   sobrecarga de búsqueda. Los proveedores trabajan en paralelo.
5. Revisar `enlace=`, `emitido`, `fin=`, `limite=` y `enlacesUnicos=`.
   El primer enlace limpio se entrega por lotes de 250 ms sin acortar el plazo
   de otros extractores. La consulta coreana 참교육 debe mostrar
   `U+CC38 U+AD50 U+C721`. Kimera puede omitir una sobrecarga sin afectar al resto.
6. Para identificar embeds, correlacionar por hora con los logs propios de cada
   extensión en Logcat de Android Studio, filtrando por `package:com.prisma.stream`.
   El filtro de CatalogCore por sí solo no muestra esos eventos. Evitar compartir
   URL completas, cabeceras, tokens o payloads. Si aparece `cancelado` antes del
   plazo, comprobar si Prisma canceló la reproducción o el proveedor canceló su tarea.
