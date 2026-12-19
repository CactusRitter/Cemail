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

## Reglas del proyecto
### Diseño (obligatorio)
- Misma identidad visual que Celander (versión 1.07) y Cenotes: cristal esmerilado, resortes, acentos, claro/oscuro. Referencia en código: `D:\cesar\Documents\Claude Projects\Cenotes` (`ui/theme/Theme.kt`, `ui/glass/Glass.kt`).
- Usa `CemailTheme`, `Modifier.glass(...)`, `GlassBackground`, `GlassPill`, etc. No inventes colores, radios ni animaciones nuevas: si falta algo, se añade al sistema de diseño y se avisa.
- Nada de colores fijos en las pantallas: siempre `MaterialTheme.colorScheme` y `LocalGlass`.

### Idiomas (obligatorio)
- La app usa el idioma del sistema. **Ningún texto visible al usuario puede ir escrito en el código**: todo en `res/values*/strings.xml` y se usa con `stringResource(...)` / `context.getString(...)`.
- `values/strings.xml` es inglés (idioma por defecto y de reserva). `values-es/strings.xml` es español y `values-de/strings.xml` alemán (con «du», como las apps de Google y Samsung). Cada clave nueva se añade **a la vez en todos** los `values-xx`.
- Detalle de idiomas (plurales, formatos de fecha, RTL, añadir idioma): `docs/HISTORIAL.md`.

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

## Normas comunes de todas las apps Ce
Normas, ahorro de tokens, dispositivos reales, turnos (`emu-lock.ps1 acquire Cemail`), burn-in, informes a la líder, nube e inventario: `D:\cesar\Documents\Claude Projects\Ce\CLAUDE.md` y `D:\cesar\Documents\Claude Projects\Ce\docs\AHORRO.md` (léelos al empezar). Estado y pendientes de esta app: `docs/TRASPASO.md`. Inventario de funciones: `docs/FUNCIONES.md` y `CeKit/docs/FUNCIONES.md` (actualizar en el mismo commit que cambie una función). Emulador: siempre `scripts/emulator.ps1` (start/shot/stop, sin ventana). Material movido (emulador detallado, estilo de código, bloques comunes antiguos): `docs/HISTORIAL.md`.
