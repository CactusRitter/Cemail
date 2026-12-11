# Cemail

Cliente de correo **solo para Gmail** (de momento) para Android. Forma parte de las apps "Ce" de César Caballero y su amigo Jonathan, junto con **Celander** (calendario) y **Cenotes** (notas): las tres comparten el mismo diseño. No se publica en Play Store: es para uso propio y de amigos (APK).

- Paquete / applicationId: `com.cemail.app`
- Kotlin + Jetpack Compose (Material 3), un único módulo `:app`
- minSdk 26 · compileSdk 37 (lo exigen las librerías AndroidX actuales) · targetSdk 36 · Java 17
- AGP 9.5 (Kotlin integrado: **no** se aplica `org.jetbrains.kotlin.android`) · Gradle 9.9 · Kotlin 2.4
- Las versiones de todas las dependencias están en [gradle/libs.versions.toml](gradle/libs.versions.toml); no pongas versiones en los `build.gradle.kts`.

Documentación:
- [docs/DESIGN.md](docs/DESIGN.md): diseño compartido con Celander y Cenotes (**leer antes de tocar la interfaz**)
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): decisiones, capas, modelo de datos y sincronización
- [docs/ROADMAP.md](docs/ROADMAP.md): fases de la v1 y su estado
- [docs/OAUTH_SETUP.md](docs/OAUTH_SETUP.md): registro en Google y firma del APK

## Comandos

```bash
./gradlew assembleDebug          # compilar APK de depuración
./gradlew installDebug           # instalar en el emulador/dispositivo conectado
./gradlew testDebugUnitTest      # tests unitarios (JVM)
./gradlew connectedDebugAndroidTest  # tests instrumentados (requiere emulador)
./gradlew lintDebug              # lint de Android
./gradlew assembleRelease        # APK firmado (necesita keystore.properties)
```

En Windows, `gradlew.bat`. Emulador disponible: `Pixel_API_36`. El SDK está en `%LOCALAPPDATA%\Android\Sdk` (ver `local.properties`).


### Publicar una versión
Siempre con el script, nunca a mano: es el que pone las notas en la app (`res/raw*/changelog.txt`, lo que sale en «Novedades»); la 2.10.3 se publicó a mano y salió sin ellas.
1. Escribir `release-notes/x.y.z.md` con `## en`, `## es` y `## de`, y hacer commit (el árbol debe estar limpio).
2. `powershell -NoProfile -ExecutionPolicy Bypass -File CeKit\scripts\release.ps1 -Version x.y.z -DryRun` y, si todo está en orden, sin `-DryRun`: sube la versión, pasa «Sin publicar» a la versión, compila y firma, copia el APK a `G:\Mi unidad\Ce Apps\Cemail\`, hace commit y push y crea la *release* de GitHub (la app avisa leyendo la última).

### Emulador sin ventana
Usa siempre [scripts/emulator.ps1](scripts/emulator.ps1) en lugar de lanzar `emulator.exe` a mano: arranca el emulador **oculto y sin ventana ni consola** (`-no-window`), y las capturas de pantalla funcionan igual.

```bash
powershell -File scripts/emulator.ps1 start          # arrancar (≈45 s)
powershell -File scripts/emulator.ps1 shot out.png   # captura de pantalla
powershell -File scripts/emulator.ps1 stop           # apagar al terminar
powershell -File scripts/emulator.ps1 window         # arrancar CON ventana, solo si el usuario quiere verlo
```

## Reglas del proyecto

### Diseño (obligatorio)
- Misma identidad visual que Celander (versión 1.07) y Cenotes: cristal esmerilado, resortes, acentos, claro/oscuro. Referencia en código: `D:\cesar\Documents\Claude Projects\Cenotes` (`ui/theme/Theme.kt`, `ui/glass/Glass.kt`).
- Usa `CemailTheme`, `Modifier.glass(...)`, `GlassBackground`, `GlassPill`, etc. No inventes colores, radios ni animaciones nuevas: si falta algo, se añade al sistema de diseño y se avisa.
- Nada de colores fijos en las pantallas: siempre `MaterialTheme.colorScheme` y `LocalGlass`.

### Idiomas (obligatorio)
- La app usa el idioma del sistema. **Ningún texto visible al usuario puede ir escrito en el código**: todo en `res/values*/strings.xml` y se usa con `stringResource(...)` / `context.getString(...)`.
- `values/strings.xml` es inglés (idioma por defecto y de reserva). `values-es/strings.xml` es español y `values-de/strings.xml` alemán (con «du», como las apps de Google y Samsung). Cada clave nueva se añade **a la vez en todos** los `values-xx`.
- Plurales con `<plurals>`, nunca concatenando. Textos con variables con `%1$s`, no con concatenación.
- Fechas, horas y tamaños de archivo con los formateadores de la plataforma según el locale (`DateUtils`, `java.time.format` con `FormatStyle`, `Formatter.formatShortFileSize`).
- Añadir un idioma nuevo = crear `values-xx/strings.xml`. `generateLocaleConfig` registra el idioma automáticamente para el selector de idioma por app de Android 13+.
- Diseño compatible con RTL (`start`/`end`, nunca `left`/`right`).

### Arquitectura
- Simple, como Cenotes: **sin Hilt**. Las dependencias se crean de forma perezosa en `CemailApplication`; los ViewModels usan un `ViewModelProvider.Factory`. Navegación con estado de Compose, sin `navigation-compose`.
- Offline-first: **Room es la única fuente de verdad** para la UI. La UI observa `Flow`s de la base de datos; la red solo escribe en la base de datos.
- La UI nunca llama a la API de Gmail ni a Room directamente: pasa por los repositorios.
- Toda E/S de red en `Dispatchers.IO` (OkHttp síncrono, o `suspend` con `await`).
- El trabajo en segundo plano (sincronización, envío pendiente) va con WorkManager.

### Seguridad y privacidad
- Tokens OAuth cifrados con una clave del Android Keystore (AES-GCM). Nunca en texto plano, nunca en logs.
- El HTML de los correos se sanea con jsoup y se muestra en un `WebView` con JavaScript desactivado. Las imágenes remotas se bloquean por defecto (píxeles de rastreo).
- Solo HTTPS. Sin copia de seguridad en la nube (`data_extraction_rules.xml`).
- El ID de cliente de OAuth va en `local.properties` y la firma en `keystore.properties` (ninguno se sube a git) y llega al código vía `BuildConfig`.

### Estilo de código
- Identificadores, nombres de clases y comentarios de API en inglés; comentarios explicativos pueden ir en español.
- Estilo oficial de Kotlin (`.editorconfig`). Compose: un `@Composable` sin estado por pantalla + su ViewModel; `@Preview` para los componentes.
- Tests: lógica de dominio y parseo (MIME, respuestas de Gmail) con JUnit; DAO de Room con tests instrumentados. Para la API de Gmail usa dobles de prueba de la interfaz de `data/gmail`.

## Ahorro de tokens (norma de César para todas las apps Ce)
Lee `D:\cesar\Documents\Claude Projects\Ce\docs\AHORRO.md`: subagentes para leer/comparar/buscar (resumen de 10-15 líneas), salidas siempre recortadas, mensajes cortos entre sesiones, modelo barato en tareas mecánicas, y mantener `docs/TRASPASO.md` de esta app al día (aviso a César «conviene /clear» al cerrar un bloque grande).

**Informar a la líder:** al cerrar cada bloque, `SendMessage` a «Ce Líder» con un resumen de máximo 6 líneas (qué hiciste y commit, decisiones de diseño que tomaste, qué no probaste, qué le pides a César). César no debe ser el único que se entera.

**Consolas y cuentas:** lo ya hecho (Google Cloud, Entra, claves, webs, dispositivos) está en `D:\cesar\Documents\Claude Projects\Ce\docs\NUBE.md`; mírelo antes de abrir una consola o preguntar a César, y anota allí lo nuevo.

**Reutilizar antes de inventar:** antes de decir «no se puede» o diseñar algo, busca si otra app Ce ya lo resuelve (`Ce/docs/NUBE.md`, `Ce/docs/ECOSYSTEM.md`, `docs/` de las otras apps; un subagente barato con resumen de 5 líneas). Lo que una app ya sabe hacer, las demás lo copian.

## Dispositivos reales y mensajes entre sesiones (César, 2026-11-21: vale sin volver a preguntar)
- Se puede instalar y probar en el **S26** `RFGL107KERL` (`--user 0`) y en la **tableta** `R52Y806MWSP` con `adb -s <serie> install -r` (nunca desinstalar ni borrar datos; nunca `installDebug` ni `connectedAndroidTest` sin `ANDROID_SERIAL`). Con la pantalla SIEMPRE encendida durante la prueba: `adb -s <serie> shell svc power stayon true` y `false` al terminar. El **OPPO** `3B165C00LH900000` es el móvil principal de César: NO tocarlo sin que él lo pida. Correos de prueba: solo entre cuentas propias de César, con asunto de prueba. Si dos sesiones usan el mismo móvil, mirar antes `topResumedActivity` y esperar.
- Enviar mensajes a «Ce Líder» y a las demás sesiones Ce con `SendMessage` está permitido y esperado (resúmenes, preguntas, avisos): no hace falta pedir permiso a César.

## Normas comunes, turnos y traspaso (César, 2026-11-22)
- Las normas de toda la familia Ce están en `D:\cesar\Documents\Claude Projects\Ce\CLAUDE.md`; léelo al empezar. El estado y los pendientes de esta app, en `docs/TRASPASO.md`.
- **Turnos**: emulador, S26 y tableta son de uno solo a la vez: `powershell -NoProfile -ExecutionPolicy Bypass -File "D:\cesar\Documents\Claude Projects\Ce\scripts\emu-lock.ps1" acquire Cemail` (añade `-Dev s26` o `-Dev tableta` para esos), y `release Cemail` al acabar.
- **Burn-in**: pantalla del móvil encendida solo mientras se prueba; al acabar `stayon false` y `input keyevent KEYCODE_SLEEP`.
- **Sesiones bajo demanda**: la sesión se cierra al terminar la tarea (deja `docs/TRASPASO.md` al día) y se abre otra nueva cuando haga falta.

## Inventario de funciones
`docs/FUNCIONES.md` (y `CeKit/docs/FUNCIONES.md` para lo común): leerlo antes de proponer o programar algo y actualizarlo en el mismo commit que añada, cambie o quite una función.
