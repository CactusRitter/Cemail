# Cemail: funciones

Inventario de lo que la app YA hace (2026-11-27). Mirarlo antes de proponer o programar algo; actualizarlo en el mismo commit que añada, cambie o quite una función. Sacado del código y los changelogs, sin probar en dispositivo.
Rutas relativas a `app/src/main/java/com/cemail/app/`. Lo compartido: `CeKit/docs/FUNCIONES.md`.

## Cuentas
- Gmail con sincronización incremental (data/gmail/GmailApi.kt), Outlook (data/graph/GraphApi.kt), IMAP/SMTP sin búsqueda en servidor ni etiquetas (data/imap/)
- Varias cuentas: orden, predeterminada, color y foto (ui/mail/AccountSwitcher.kt)
- Push de Gmail (data/push/Push.kt) y sincronización en segundo plano (sync/SyncWorker.kt)
- Cambios sin conexión (leído, destacado, mover, etiquetas): cola persistente en la tabla `pending_changes`, se vacía al empezar cada sincronización; lo que el servidor rechaza una semana se descarta (data/mail/PendingChanges.kt)
- La sincronización conserva siempre los pospuestos y fijados aunque salgan de la ventana (data/mail/SyncWindow.kt); la completa de Gmail (cada 6 h, también en segundo plano) compara todas las etiquetas y repasa por turnos los de fuera de la ventana
- Sesión caducada: aviso «Vuelve a entrar en…» al segundo rechazo y recordatorio a los 3 días (data/auth/SignInWatch.kt)
- Tope de la copia local: 1.000 correos por carpeta y cuenta, sin contar destacados, fijados ni pospuestos; al arrancar el proceso, nunca con algo en pantalla; limpia también `kept_messages` y las imágenes incrustadas huérfanas de Gmail (data/mail/LocalLimit.kt, `LocalLimitTest`)

## Bandeja y organización
- Bandeja unificada; Recibidos, Enviados, Borradores, Salida, Programados, Pospuestos, Destacados, Spam, Papelera, Archivo (ui/mail/MailApp.kt, ListScreen.kt)
- Etiquetas y subetiquetas (ui/mail/LabelSection.kt); tirar para actualizar; vaciar papelera y spam
- Gmail: abrir Archivo o tirar en él trae todo lo archivado desde la última vez (máx. 500; la primera, 50) aunque la etiqueta no se sincronice (`refreshArchive`, `after:`); aparecen también en la etiqueta, sin aviso
- No leídos: escalón 3D de la tarjeta (relleno algo más claro y un muro grueso debajo). Es intencionado, pedido por César: las franjas bajo esas filas no son un fallo
- Gestos izquierdo/derecho configurables (data/SwipeAction.kt); deshacer archivar, borrar y spam
- Posponer (SnoozeWorker.kt); silenciar conversación; darse de baja de listas (data/mail/Unsubscribe.kt)

## Lectura
- Final del correo (ui/mail/ReaderEnd.kt): fundido sobre la píldora mientras queda correo; al final la tarjeta se acorta con el desplazamiento y acaba sobre la píldora (HTML y texto plano), sin la sombra 3D del cristal por fuera (como arriba; en Brutalista la tarjeta lleva la sombra dura y las esquinas de la píldora, sin recortar)
- HTML saneado, imágenes incrustadas, bloqueo de imágenes externas y de cualquier otra carga de red (data/gmail/HtmlSanitizer.kt, ui/mail/RichHtml.kt)
- Adjuntos (ui/mail/AttachmentViews.kt; no abre aplicaciones: `AttachmentFinder.isApp`), en caché por su posición en el mensaje, 30 días (data/mail/AttachmentCache.kt); guardar .eml y ver original; responder, a todos, reenviar
- Invitaciones .ics (parte text/calendar o adjunto; Gmail, Outlook, IMAP): tarjeta con título, fecha, lugar, X para cerrarla (vuelve al reabrir el correo) y «Añadir al calendario» (cualquier app, ACTION_INSERT + extra `com.celander.app.extra.ICS`); canceladas: aviso y, con Celander, «Abrir en Celander» (data/mail/Ics.kt, CalendarParts.kt, ui/mail/InviteCard.kt)
- Citas escritas en el texto (en, es, de; solo si no hay .ics): ML Kit Entity Extraction en el móvil, referencia la fecha del correo, la misma tarjeta con «Visto en el texto», máx. 2 (data/mail/Appointments.kt, TextDates.kt). Las fechas con mes en letra y año se leen en los tres idiomas aunque el correo se tome por otro (`namedMonths`). Las fechas numéricas son día/mes; sin año solo con barra (en alemán también «5.12.» y «5.12») y tras una palabra («on», «el», «am»…) o un día de la semana, o seguidas de una hora. Los tramos horarios dan inicio y fin (solo con señal de que son horas: «:», am/pm, «Uhr», «de las… a las…», «de la tarde»). Las líneas de horarios de apertura («Montag bis Freitag», «opening hours», «horario de atención»…) no se sugieren. Reglas: solo lo escrito por el remitente (sin citas ni firma); no pasado ni a más de ~400 días; una palabra de cita cerca o en el asunto, o las dos etiquetas «Datum:/Uhrzeit:» («Fecha/Hora», «Date/Time»); nada de facturas, ofertas, vencimientos; hora sin día, fuera; sin listas (List-Unsubscribe/List-Id), spam ni papelera; sin modelo, red o cabeceras no se muestra nada. Título = asunto sin Re:/Fwd:; sin tramo, +1 h; solo fecha = todo el día

## Redactar y enviar
- Para/Cc/Cco, selector de remitente, formato, adjuntos (ui/mail/ComposeScreen.kt); contactos del teléfono (data/mail/Contacts.kt)
- Todo envío pasa por la bandeja de salida y se queda en ella hasta que el servidor lo confirma: Message-ID propio (también en `X-Cemail-Id`), estado en la tabla `send_states`; tras un corte se pregunta al servidor antes de reenviar (Gmail; Outlook e IMAP solo pueden decir «sí»), y lo dudoso o fallido vuelve a Borradores con sus adjuntos y un aviso (data/mail/OutboxDelivery.kt, SendLogic.kt)
- Enviar más tarde (OutboxWorker.kt); deshacer envío 5-30 s (data/mail/Outbox.kt); un programado se reabre tal como se escribió
- Copia local de lo que se está escribiendo, a los 2 s de parar y al salir; se reabre si Android cerró la app (ui/mail/ComposeCopy.kt)
- La cita de una respuesta guardada se marca con fecha y huella del mensaje, nunca con un id local (data/mail/QuoteMark.kt)
- Un borrador abierto y cerrado sin cambios no se reescribe; borradores en servidor y teléfono (sin la firma HTML, que vuelve al reabrir por la marca `data-cemail-signature`; los adjuntos se bajan del servidor al reabrir, ui/mail/MailViewModel.kt)
- Firmas HTML por cuenta, importables (data/gmail/SignatureHtml.kt)

## Búsqueda, avisos y accesos
- Búsqueda sin conexión con from: e is:unread (data/mail/Search.kt) y en el servidor
- Botón rápido sobre Redactar (ui/mail/QuickButton.kt)
- Notificaciones, una por correo y agrupadas por cuenta, con Leído, Posponer, Eliminar (notify/); se quitan al leerse el correo aquí o en otro dispositivo; canal aparte «Problemas» (envíos fallidos, volver a entrar); texto sin HTML, enlaces ni marcas sueltas (notify/NotificationText.kt, también el resumen de la lista)
- 2 widgets (widget/Widgets.kt), 4 atajos, recibe «Compartir» y mailto:

## Ajustes y datos
- Apariencia (kit), mensajes, gestos, notificaciones, sincronización, imágenes, firma, cuentas
- Copia .zip manual (data/backup/Backup.kt); Diagnóstico y actualizaciones (kit)
- Modo de ejemplo solo en depuración (data/mail/DemoData.kt)

## No tiene
VIP, horas de silencio, plantillas, respuestas rápidas, bloqueo con huella, copia automática, exportar PDF/imprimir, aceptar/rechazar invitaciones, crear evento o nota desde un correo, tile de ajustes rápidos, Wear OS.
