# StickerBoard: conocimiento del proyecto

Fork de [EweSticker](https://github.com/FredHappyface/Android.EweSticker) convertido en
tablero de stickers (sin teclado QWERTY) que convierte cualquier imagen/video al formato
que WhatsApp reconoce, y lo envía directo o con diálogo según se configure.

## Spec de stickers de WhatsApp (verificado)

- Estático: WebP, exactamente 512×512, ≤ 100 KiB.
- Animado: WebP animado, 512×512, ≤ 500 KiB, duración total ≤ 10 s,
  duración por frame ≥ 8 ms (nuestro mínimo interno: 20 ms).
- Ícono de bandeja: PNG 96×96, ≤ 50 KiB.
- Packs oficiales (API de proveedor): 3–30 stickers, todos estáticos o todos
  animados, nunca mezclados. No lo usamos (fricción de "agregar a WhatsApp").

## Cómo negocia WhatsApp con los teclados (verificado con app de diagnóstico)

- El teclado envía vía `InputConnectionCompat.commitContent(mimeType, uri)`.
- WhatsApp declara (inestable según el campo de texto, a veces `[]`):
  `image/gif, video/x.looping_mp4, image/jpeg, image/jpg, image/png, image/webp.wasticker`.
- **Etiqueta `.wasticker`**: los bytes WebP comprometidos como `image/webp.wasticker`
  se mandan DIRECTO como sticker, sin diálogo. Es el camino determinista.
- **Originales**: `image/gif` aceptado → WhatsApp muestra su diálogo de sticker
  (como Gboard: manda el GIF original sin convertir). JPEG/PNG originales aceptados
  caen en la lotería de heurísticas de contenido de WhatsApp: PNG con borde blanco
  estilo sticker → sticker directo; PNG con fondo negro opaco → imagen normal.
- Conclusión: en modo directo convertimos TODO a WebP + etiqueta `.wasticker`;
  en modo diálogo mandamos el original aceptado y WhatsApp hace la conversión.

## Estándar de fps (Giphy)

Guía oficial de creación de GIFs de Giphy (support.giphy.com, artículo 360019914771):

1. Subidas limitadas a 15 s, recomendado ≤ 6 s.
2. Límite 100 MB, recomendado ≤ 8 MB.
3. Video fuente 720p máx., recomendado 480p.
4. El contenido se ve en pantallas chicas / ventanas de mensajería.
5. Sus apps optimizan tamaño (con sutiles cambios de tamaño/velocidad).
6. Minimizar frames totales: < 200 bien, **< 100 mejor aún**.

Nótese: la guía oficial NO fija un fps — fija conteo de frames (<100) + duración
corta + fuente chica. El "15–24 fps" viene de fuentes secundarias. Nuestro modo
fps-priority (4 s @ 15 fps = 60 frames) cae justo en su recomendación; 24 fps
solo tiene sentido si el loop de presupuesto lo sostiene.

## Hallazgos del dispositivo (nada de esto está documentado)

- `MediaMetadataRetriever` NO abre WebP animados (`setDataSource failed 0x80000000`).
  Decodificamos WebP animados con `WebpFrameDecoder` propio (parse RIFF + VP8/VP8L
  por frames, fusión de parches, delays reales).
- `getScaledFrameAtTime` en webm devuelve 30 veces el MISMO frame. Los webm/mkv
  ya no se muestrean directo: van a transcodificación y se muestrea el MP4
  resultante (que sí hace seek bien).
- Cada seek de MMR cuesta ~180 ms secuencial (5,3 s para 29 frames). El muestreo
  va en 4 carriles paralelos (un retriever por carril) → ~1,5 s.
- Tasa de muestreo dinámica: fps del archivo (metadata) clamped a [15, 24];
  sin metadata, 15. Los GIF/WebP conservan su cadencia nativa por delays.
- Media3 Transformer necesita hilo con Looper: hay que correrlo en `Dispatchers.Main`
  (el transcode pesado igual va en sus hilos internos). Con timeout de 120 s porque
  un export colgado cuelga el envío para siempre.
- **Trampa de `Bitmap.createBitmap(src, x, y, w, h)`**: con los bounds completos de
  un bitmap de software devuelve un ALIAS que comparte el buffer nativo. Al reciclar
  el original, el "normalizado" muere (`Can't compress a recycled bitmap`). Los MMR
  (hardware) y las ramas con escalado no crasheaban, por eso solo petaba el WebP
  animado de 512×512. Regla: normalizar siempre copiando por Canvas a un bitmap
  fresco, nunca con `createBitmap(src, ...)` + reciclado posterior.
- Los frames parciales (ANMF con x/y/w/h, blend+keep `0x02`) son lo que permite
  15+ fps dentro de 500 KiB — igual que los WebP de referencia (65 parches × ~13 KiB).
  Dimensiones de parche pares (el codificador VP8 lo agradece).
- `diffBox` compara con UMBRAL (48), no igualdad exacta: los frames decodificados
  de fuentes lossy traen ruido ±1 en casi cada píxel, y la igualdad exacta hacía
  cada diff full-canvas (cero parciales, presupuesto devorado en keyframes).
- Re-encodear todo a VP8 lossy q85 mete pérdida generacional visible ("horrible")
  sobre todo en GIFs de colores planos. Los parciales dan margen 3-5×; si no
  alcanza, el próximo paso es lossless para fuentes GIF.
- Taps repetidos durante conversiones lentas derriten el teléfono y mandan el sticker
  N veces: mutex por archivo (`tryLock`, se ignora el tap duplicado). La caché en
  disco hace instantáneo el siguiente tap.

## Arquitectura

- `StickerSender.sendSticker`: decide ruta (original / animado / estático / video),
  lee ajustes (`directSend`, `cropCover`, `preferFps` de `backup_prefs`).
- `StickerConverter`: estáticos → WebP 512×512 ≤ 100 KiB (coil + loop de calidad).
  Contain por defecto (imagen completa + padding transparente), cover opcional.
- `AnimatedStickerEncoder`: GIF (GifDecoder propio) / WebP (`WebpFrameDecoder`) /
  video (MMR a ~15 fps) → `DeltaEncoder` (keyframes + parches) → mux manual
  VP8X/ANIM/ANMF. Reintentos: menos frames → menor calidad → estático.
- `VideoTranscoder`: plan B para video → MP4 H.264 sin audio ≤ 6 s (`video/x.looping_mp4`).
- `WebpProbe`: `isAnimated` (scan ANMF), `animatedCompliant` (512² + ≤500 KiB + ≤10 s).
- Caché en `files/stickers/__converted__/` (`s`-estáticos, `a`-animados, `v`-mp4);
  los directorios con prefijo `__` se excluyen de los packs visibles.

## Ajustes (app, `backup_prefs`)

- `directSend` (def. on): convertir todo y mandar directo vs. originales + diálogo.
- `cropCover` (def. off): recortar para llenar vs. encajar completo.
- `preferFps` (def. on): animaciones largas recortan duración (~15 fps) vs.
  conservan duración bajando fps. Calidad más suave siempre como último recurso.
- `keyOutBackground` (def. off): flood-fill desde las esquinas (tolerancia 60)
  vuelve transparente un fondo uniforme.

## Video: decode secuencial (build38)

- Muestrear con MMR cuesta ~180 ms por seek (re-decodifica desde el keyframe):
  ~6 s por clip, y 4 retrievers en paralelo NO aceleran (el mediaserver
  serializa). Camino principal: `MediaExtractor + MediaCodec + ImageReader`
  (cada frame se decodifica una vez por hardware, se convierten de YUV solo los
  kept, ~15 fps cadencia nativa). Fallback: seeks MMR → transcode → estático.
- Achicar un mux excedido NUNCA re-decodifica: `halveFrames` (dura×2 cada
  2 frames) y solo como último recurso se re-decodifica más suave (q85→70→55).
- Alpha se preserva: el chunk ALPH viaja junto a su VP8/VP8L dentro de cada ANMF.
- Detección de animación WebP: bit 4 (0x10) de VP8X, no 0x02 (ese es alpha).

## Build40: tres bugs de plataforma

- Coil: `drawable.toBitmap()` puede devolver el bitmap COMPARTIDO de su caché;
  reciclarlo mata a la grilla (`Canvas: trying to use a recycled bitmap` en un
  ImageView, proceso muerto, teclado reiniciado). Regla: copiar antes de tomar
  ownership. (Este crash existía desde que convertimos estáticos; en la era de
  diálogo no había conversiones y "todo andaba".)
- `android.media.Image.getTimestamp()` está en NANOsegundos: dividir por
  1 000 000. Con /1000 el `ti` saltaba al final en el 2.º frame (videos de 2
  frames).
- Planos YUV: los buffers pueden traer `position != 0` (offset de su vista a
  memoria compartida del decoder, UV intercalado); las lecturas absolutas deben
  sumar esa base o U/V caen en padding cero y todo sale verde.
- YUV: cada plano tiene sus propios strides y la última fila es compacta (sin
  padding). Un `get()` absoluto fuera de rango hace SIGSEGV bajo el JIT en vez
  de lanzar excepción (backtrace: `DirectByteBuffer.get`, familia del 17:16 en
  adelante). Regla: acotar cada lectura al `limit()` del plano.
- Skia (`SkPixelRef`, familia del 15:50) = bitmap reciclado dibujado por coil;
  se arregló copiando antes de tomar ownership (build40).

## Build42: adiós YUV a mano

- El SIGSEGV sobrevivió al acotado (build41): las lecturas estaban dentro de
  límites, así que no era OOB sino algo del ciclo MediaCodec/ImageReader en
  este equipo. Decisión: borrar el camino, no debuggearlo más. Los videos van
  por `MediaMetadataRetriever.getFramesAtIndex` (API 28+, un pase secuencial
  por hardware con Bitmaps del framework) con `sampleVideo` (seeks) de
  fallback. `decodeVideoCodec`/`pollImage`/`yuvToBitmap` quedan muertos hasta
  confirmar el reemplazo (borrar después).
## Build43: hardware VP8 (temporal) + WebP-decoder ALPH fix

- Anatomía del sticker dorado (STK-20260828-WA0011, 481 KB, real de
  WhatsApp): 93 frames full-canvas de 29 ms, VP8 de ~5 KB con compresión
  TEMPORAL (frames P), flags ANMF 0x03, VP8X 0x0A (EXIF|ANIM), trailer EXIF.
  Nuestro intra-only (4 frames de 86 KB) es el opuesto exacto y nunca puede
  competir: `Bitmap.compress` no hace predicción temporal.
- `Vp8FrameEncoder`: alimenta los bitmaps 512² al encoder VP8 por hardware
  del equipo (`c2.exynos.vp8.encoder`, confirmado en
  `/vendor/etc/media_codecs_c2.xml`), entrada NV12, 1 keyframe cada 10 s
  (resto P), bitrate dimensionado al presupuesto (460 KiB / duración).
  Corre en paralelo al legacy dentro de `DeltaEncoder.add()` (copia
  sincrónica, sin ownership); se elige su mux solo si todo es opaco
  (`alpha == null` en todos los legacy) y entra en presupuesto.
- `WebpFrameDecoder`: los ANMF pueden traer varios sub-chunks (VP8+ALPH);
  el código asumía uno solo y envolvía basura → frames corruptos/perdidos
  en webp animados con transparencia. Ahora parsea sub-chunks y envuelve
  VP8+ALPH en el still para BitmapFactory.
- GIFs: en modo directo van al conversor (VP8 incluido); en modo diálogo
  siguen como originales.
- Lección del hilo de ImageMagick/mogrify (corrompe webp animados perdiendo
  frames): los conversores ingenuos pierden frames; nosotros componemos por
  frame contra archivo de referencia. Reemplazo de alto nivel pendiente:
  `coil ImageDecoderDecoder` (API 28+) también decodifica WebP animado.

## Build46: keyframe fantasma + EXIF dorado + keyOut en estáticos

- Teoría del "estático en WhatsApp": el encoder VP8 devuelve n-1 y el
  faltante podría ser el PRIMER frame (sync/key). Un stream que arranca
  con P-frame no decodifica → primer frame congelado. Fix: duplicado de
  warmup del primer frame + log de índices de keyframes (bit 0 del tag VP8)
  para verificar.
- Mux espeja al dorado byte a byte en layout: VP8X con bit EXIF (0x0A
  opaco / 0x1A con alfa) + chunk EXIF de 402 bytes (TIFF de Sticker.ly con
  sticker-pack-id) al final, como el golden.
- keyOut (quitar fondo uniforme) ahora también en estáticos: estaba desde
  build38 solo en animados y apagado por defecto (Ajustes → quitar fondo).
  `keyOutUniformBackground` pasó a internal para reusar.
- Claves de cache versionadas con ajustes (`a…_c0k0p1`, `s…k0`): cambiar
  cover/keyOut/preferFps reconvierte en vez de servir bytes viejos.

## Build47: el transporte, no los bytes (grantUriPermission explícito)

- Las 11 denegaciones `SecurityException` del log son TODAS
  `__converted__/*.webp` leídas por uid 10371 (= com.whatsapp, verificado):
  WhatsApp intenta leer el archivo segundos después del commit y el sistema
  lo niega. Estáticos, originales y as-is jamás denegados. Los bytes podían
  estar perfectos desde build44 — WhatsApp nunca llegaba a leerlos.
- Fix: `grantUriPermission(package, uri, FLAG_GRANT_READ_URI_PERMISSION)`
  explícito antes de cada commit (grant durable de la app, independiente
  del flag del framework). El manifest ya tenía `grantUriPermissions=true`.

## Build48: aplanar a opaco + instrumentar VP8 (pendiente de prueba)

- Log 18:37 (build47, transporte ya sano, sin denegaciones): face.webp VP8
  `done 65f/326KB` pero pista descartada en silencio por alfa; videos sin
  `done` (addFrame retornaba falso silencioso → vp8=null → legacy).
- Fix 1: `normalize()` aplana frames animados sobre blanco opaco (salvo
  keyOut): el path de teclado solo anima VP8 opaco (golden), y de paso las
  barras de contain ya no salen negras. Sin cambio de clave de cache:
  k0 ahora es aplanado y el purge de instalación invalida lo viejo.
- Fix 2: los 4 `return false` silenciosos de `addFrame` ahora loguean
  (encoder gone / bad size / dequeue timeout / input null) + log cuando
  VP8 se salta por alfa o viene vacío.

## Build49: el byte 403 (EXIF impar rompe el demuxer)

- PIL (libwebp de referencia) sobre nuestros archivos: golden OK (93
  frames), nuestro `could not create decoder object` = el CONTENEDOR es
  rechazado, no los frames (bitstreams VP8 válidos: key 9D012A 512x512).
- Única diferencia estructural vs golden: EXIF 403 bytes (impar, nuestro
  hex copió un byte de más) vs 402. El walk RIFF se pasa 1 del EOF.
- Fix: pad byte cuando el EXIF es impar (spec: el pad no cuenta en size).

## Build53: ANMF 0x01 para frames opacos (fantasma blanco con 0x03)

- Todo funciona (estaticos directo, GIFs por dialogo, videos/webp animados
  como .wasticker), pero los webp animados parpadean en blanco con contornos
  fantasma: blend (0x03) sobre canvas con alpha que nuestros VP8 no traen.
- Full-opaque frames ahora 0x01; parciales/alpha siguen 0x02.
- ENCODE_VERSION 53.

## Build45: EXIF temprano invalida el fast path as-is

- Golden por teclado: ANIMA. El path teclado sí puede con webp animados.
- STK-20261102-WA0070 vs golden: el STK lleva EXIF en el medio (entre ANIM
  y ANMF) + flag ALPHA espurio; el golden al final + flags 0x0A. El STK
  as-is llega como "no carga".
- `animatedCompliant` ahora devuelve false si hay EXIF antes del primer
  ANMF → esos webp van al conversor (salida estilo dorado, sin EXIF).
- mp4 ~4 s (MMR indexed ~3 s) vs webm 1-2 s (transcode+sample). Pendiente:
  evaluar transcode-first también para mp4.

## Build44: el encoder VP8 retenía 1 frame + mux espejo del dorado

- El encoder VP8 funciona pero devuelve siempre n-1 (in=65 out=64,
  in=48 out=47 en mp4/webm/GIF/webp): retiene un frame (latencia interna).
  La regla 1:1 estricta lo descartaba TODO. Ahora se acepta `out >= in-1`
  (pad de duración en la cola) — solo un faltante mayor es pérdida real.
- STK-20261102-WA0070 (466 KB, 512², 33 frames 30/60 ms, EXIF de 111 bytes
  entre ANIM y ANMF, flags VP8X 0x1A = ALPHA|EXIF|ANIM): estructuralmente
  válido, `animatedCompliant` lo deja pasar as-is, y WhatsApp lo muestra
  como "no carga". Los bytes son idénticos a un sticker real de WhatsApp,
  así que la falla estaría en validación del path teclado, no en el archivo.
  Test pendiente: mandar golden.webp (EXIF al final, 93 frames) por teclado.
- Mux ahora espeja al dorado: VP8X 0x02 (+0x10 solo si hay ALPH), ANMF 0x03
  en full-canvas opacos (0x02 en parciales/con alfa).
- Conversión GIF propia (makeitmeme_dsHmk → 22 frames 150-230 ms, 471 KB):
  estructuralmente válida; su "mal" sería el mismo estático-en-WhatsApp.


## Build74: Fresco animated-webp (libwebp-anim on device)
Hand compositing retired for animated-WebP sources: still-decoders inflate
VP8L alpha on the top patch rows, so SRC_OVER composites trail. Fresco
animated-webp 3.9.0 gives the viewer engine plus true blend/dispose flags.
Snapshots over opaque black. Old WebpFrameDecoder kept as fallback.

## Build76: GIF both ways, no debug dumps, parallel encodes
Snap PNG dumps deleted (also ~1 s of PNG compress per conversion).
DeltaEncoder plans sequentially but encodes frames in parallel waves on
Dispatchers.Default; tiny partials promote to fulls in a second wave.
Dead MediaCodec/YUV path (decodeVideoCodec, SIGSEGV source) deleted with
its imports; vp8Frames plumbing removed (always empty since build63).
GIF sources convert to wasticker in direct mode (dialog mode keeps the
original for WhatsApp dialog). Animated WebP in dialog mode exports to
GIF via new GifEncoder (median-cut 256 + LZW + NETSCAPE loop) so the
dialog appears instead of a direct send.