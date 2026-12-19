# Material movido desde CLAUDE.md (2026-12-19), tal cual

### Emulador sin ventana
Usa siempre [scripts/emulator.ps1](scripts/emulator.ps1) en lugar de lanzar `emulator.exe` a mano: arranca el emulador **oculto y sin ventana ni consola** (`-no-window`), y las capturas de pantalla funcionan igual.

```bash
powershell -File scripts/emulator.ps1 start          # arrancar (≈45 s)
powershell -File scripts/emulator.ps1 shot out.png   # captura de pantalla
powershell -File scripts/emulator.ps1 stop           # apagar al terminar
powershell -File scripts/emulator.ps1 window         # arrancar CON ventana, solo si el usuario quiere verlo
```

- Plurales con `<plurals>`, nunca concatenando. Textos con variables con `%1$s`, no con concatenación.
- Fechas, horas y tamaños de archivo con los formateadores de la plataforma según el locale (`DateUtils`, `java.time.format` con `FormatStyle`, `Formatter.formatShortFileSize`).
- Añadir un idioma nuevo = crear `values-xx/strings.xml`. `generateLocaleConfig` registra el idioma automáticamente para el selector de idioma por app de Android 13+.
- Diseño compatible con RTL (`start`/`end`, nunca `left`/`right`).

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
