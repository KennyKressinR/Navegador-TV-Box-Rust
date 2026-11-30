# Rust TV Browser 0.5.0

Navegador Android TV / TV Box con interfaz controlable por D-pad, motor de reglas en Rust y renderizado mediante Android System WebView.

## Arquitectura

- Rust (`adblock-rust` 0.13.6) gestiona las reglas de red, las reglas cosméticas, los recursos de scriptlets, las excepciones por sitio y el contador de bloqueos.
- Kotlin es la capa Android mínima: ciclo de vida, WebView, mando, descargas y puente JNI.
- Las páginas se renderizan con el Android System WebView instalado en el dispositivo. No se empaqueta otro Chromium, Electron ni Gecko.
- Solo se mantiene una WebView viva. Las otras pestañas son registros de URL/título y se restauran al seleccionarlas.

## Protección contra anuncios y anti-adblock

La versión 0.5.0 amplía las listas de 0.4.0 e integra recursos de scriptlets:

- EasyList: anuncios y elementos cosméticos.
- EasyPrivacy: rastreadores.
- uBlock Origin `filters.txt` + `quick-fixes.txt`: reglas comunitarias y correcciones de compatibilidad.
- Brave `brave-unbreak.txt` + `brave-firstparty.txt`: reglas de compatibilidad/anti-adblock y algunos filtros de primera parte; `brave-firstparty` también aporta reglas cosméticas para avisos y ventanas de YouTube.
- Recursos de scriptlets publicados por Brave, cargados en `adblock-rust`.
- Las reglas oficiales de uBlock reciben únicamente el permiso de recursos uBlock; las listas oficiales Brave reciben únicamente el permiso Brave. No se conceden permisos elevados a listas arbitrarias.
- Se ejecuta un subconjunto de filtros cosméticos procedurales comunes (`:has-text`, `:matches-attr`, `:matches-css`, `:upward`, `:matches-path`, acciones de ocultar/eliminar/estilo) con un observador incremental de cambios DOM. No cubre todos los operadores posibles, como XPath, ni toda la semántica completa de uBlock.
- Cuando el proveedor WebView soporta `DOCUMENT_START_SCRIPT`, los scriptlets y selectores cosméticos se registran para ejecutarse al inicio del documento y antes del JavaScript normal de la página. En WebView antiguos sin esa función, se usa una aplicación posterior a la carga como alternativa menos eficaz.
- Las listas se actualizan desde el gestor de protección y se comprueba automáticamente si pasó un día desde la última actualización.

### YouTube y páginas anti-adblock

El motor ya puede ejecutar los scriptlets que correspondan a las reglas compatibles de las listas oficiales, y se incluye la lista Brave Unbreak además de las reglas de uBlock. Esto da una base real para contrarrestar avisos anti-adblock, incluidos algunos avisos y ventanas de YouTube que están cubiertos por las reglas de Brave Firstparty. Los anuncios de vídeo de YouTube siguen siendo un objetivo cambiante y no se garantiza su eliminación total; los cambios de entrega de anuncios pueden superar temporalmente a las listas.

No se promete que YouTube quede bloqueado para siempre ni que todas las páginas anti-adblock sean invisibles. YouTube cambia con frecuencia su entrega de anuncios y sus comprobaciones; las listas pueden tardar en adaptarse y algunas páginas pueden detectar bloqueadores por métodos que WebView no permite interceptar. Si una versión de YouTube cambia antes de que las listas se actualicen, puede aparecer un anuncio o un aviso temporalmente.

### Límites técnicos que siguen existiendo

- Android System WebView no ofrece la misma integración interna que el navegador Brave completo. El puente `shouldInterceptRequest` no observa todas las solicitudes internas, `blob:`, `javascript:`, ciertas redirecciones ni todos los recursos generados por el navegador.
- El subconjunto procedural implementado no equivale al motor de contenido completo de Brave/uBlock; reglas complejas no compatibles pueden quedar sin aplicar. Tampoco está implementado el descubrimiento continuo de nuevas clases/IDs para reglas genéricas.
- Los scriptlets de inicio dependen de que la versión de Android System WebView del TV Box soporte `DOCUMENT_START_SCRIPT`. Sin esa función, la protección anti-detección es más limitada.
- El bloqueo puede romper funciones de algunas páginas; el escudo se puede desactivar globalmente o por sitio.
- El contador mide solicitudes interceptadas y bloqueadas, no anuncios visibles ni anuncios únicos.

## Rendimiento y compatibilidad

- Una WebView viva y hasta cuatro pestañas lógicas.
- En dispositivos que Android identifica como Low RAM, las imágenes se desactivan inicialmente; se pueden activar desde la barra.
- `onTrimMemory` y `onLowMemory` limpian caché en memoria y se liberan recursos al cerrar la actividad.
- Se compilan `armeabi-v7a` y `arm64-v8a` para cubrir TV Box ARM antiguos y modernos.
- Más listas y scriptlets aumentan el uso de memoria del motor de bloqueo. El proyecto prioriza listas de uso común y parsing optimizado, pero todavía necesita mediciones en TV Box reales antes de afirmar un consumo concreto.
- No se ha medido rendimiento en hardware físico ni se garantiza compatibilidad con todas las ROM de TV Box.

## Compilar APK con GitHub Actions

1. Sube el contenido del proyecto a un repositorio GitHub.
2. Usa la rama `main` o `master`.
3. Abre Actions y ejecuta **Build Android TV APK** (también se ejecuta al hacer push).
4. Descarga el artefacto `rust-tv-browser-0.5.0-apk-arm32-arm64`; dentro estará `app-debug.apk`.

El workflow descarga las listas y el paquete de recursos Brave antes de compilar. Los archivos pequeños de `app/src/main/assets/` son marcadores de posición para builds locales; para obtener el mismo conjunto de protección que el artefacto CI, hay que reemplazarlos por las fuentes oficiales antes de compilar localmente.

## Compilación local

Requisitos: JDK 17, Android SDK 35, NDK 27.2.12479018, Rust estable, targets `aarch64-linux-android` y `armv7-linux-androideabi`, `cargo-ndk` 3.5.4 y Gradle 8.9.

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi
cargo install cargo-ndk --version 3.5.4 --locked
cargo ndk -t arm64-v8a -t armeabi-v7a -o app/src/main/jniLibs build --release --manifest-path core/Cargo.toml
gradle assembleDebug
```

## Estructura

- `core/src/lib.rs`: motor Rust, listas, scriptlets y funciones JNI.
- `core/Cargo.toml`: dependencias Rust.
- `app/src/main/java/com/tvbrowser/rusttv/MainActivity.kt`: interfaz Android TV, WebView, D-pad y actualizaciones.
- `app/src/main/java/com/tvbrowser/rusttv/BrowserNative.kt`: declaraciones JNI.
- `app/src/main/assets/`: listas de fallback y recursos Brave (los marcadores se reemplazan en CI).
- `.github/workflows/build-apk.yml`: compilación APK ARM32/ARM64 y descarga de recursos oficiales.

## Privacidad y sesión privada

La sesión privada es temporal y limpia cookies, caché y WebStorage al entrar/salir. No es un perfil WebView aislado: la limpieza afecta los datos WebView de esta aplicación de forma global. Si la app se cierra abruptamente, intenta completar la limpieza en el siguiente inicio.
