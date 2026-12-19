# Traspaso de Cemail (al día 2026-12-19)

Léelo junto a `CLAUDE.md`; inventario de funciones en `docs/FUNCIONES.md`. El traspaso anterior (hasta 2026-11-29, muy desfasado) está en `docs/archivo/`.

## Estado
- Publicada: **3.1.0** (versionCode 125, release `v3.1.0`, 2026-12-19); antes 3.0.0 y 2.10.8 (2026-12-18).
- 3.0.0/3.1.0 son de la unificación de las apps Ce: copia de seguridad, selectores de archivo y títulos de Ajustes desde **CeKit** (submódulo; tras clonar `git submodule update --init`), orden común de Ajustes (`orderedSettingsRows`), `SlidingPill`, menú ☰ solo con su botón.
- **Sin publicar** (CHANGELOG): el aviso de actualización decía siempre «Cenotes…»; ahora pone el nombre de la propia app (3 idiomas). Publicar solo cuando César o Ce Líder lo digan.

## A confirmar con César (venían del traspaso viejo; no hay constancia de que se cerraran)
- Redactar en el OPPO: fallo de scroll con la píldora de formato vista en 2.6.0 (el CHANGELOG 2.6.0 dice que De/Para/Cc/Asunto quedan fijos, pero no consta que se confirmara en el OPPO).
- Lector en el OPPO: menú ⋮ sobre el WebView y correo HTML con captura; sin probar con HTML real.
- Sin probar nunca con correos reales: invitaciones .ics de Gmail/Outlook/IMAP, Google Calendar desde Cemail, tableta.

## Decisiones de César que siguen valiendo
- Publicar por lotes; fallo grave se publica al momento. Notas del release en `## en/es/de`.
- Sin compatibilidad hacia atrás, pero nunca perder datos. Archivos compartidos (`ui/glass`, Theme…) vienen de CeKit: avisar a Ce Líder antes de tocarlos.
- Emulador/S26/tableta con turno (`emu-lock.ps1`) y siempre `ANDROID_SERIAL`; OPPO no se toca. Detalle en `Ce/CLAUDE.md`.
- Informar a «Ce Líder» (≤6 líneas) al cerrar cada bloque. Hablar a César en español.
- Push de correo: `docs/PUSH.md`. Citas en el texto (ML Kit): reglas y límites en `docs/FUNCIONES.md`.
