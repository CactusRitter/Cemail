# Cemail: funciones

Inventario de lo que la app YA hace (2026-12-22). Mirarlo antes de proponer o programar algo; actualizarlo en el mismo commit que añada, cambie o quite una función. Sacado del código y los changelogs, sin probar en dispositivo.
Rutas relativas a `app/src/main/java/com/cemail/app/` (salvo `push-worker/`, en la raíz del repo). Lo compartido: `CeKit/docs/FUNCIONES.md`.

## Cuentas
- Gmail con sincronización incremental (data/gmail/GmailApi.kt), Outlook (data/graph/GraphApi.kt), IMAP/SMTP (data/imap/): IMAP sin etiquetas ni conversaciones, pero con «Cargar más» y búsqueda en el servidor (data/imap/ImapMailRepository.kt)
- Varias cuentas: orden, predeterminada, color y foto (ui/mail/AccountSwitcher.kt)
- Push de Gmail y de Microsoft (data/push/Push.kt) y sincronización en segundo plano (sync/SyncWorker.kt)
- Cambios sin conexión (leído, destacado, mover, etiquetas): cola persistente en la tabla `pending_changes`, se vacía al empezar cada sincronización; lo que el servidor rechaza una semana se descarta (data/mail/PendingChanges.kt)
- La sincronización conserva siempre los pospuestos y fijados aunque salgan de la ventana (data/mail/SyncWindow.kt); la completa de Gmail (cada 6 h, también en segundo plano) compara todas las etiquetas y repasa por turnos los de fuera de la ventana
- Sesión caducada: aviso «Vuelve a entrar en…» al segundo rechazo y recordatorio a los 3 días (data/auth/SignInWatch.kt)
- Tope de la copia local: 1.000 correos por carpeta y cuenta, sin contar destacados, fijados ni pospuestos; al arrancar el proceso, nunca con algo en pantalla; limpia también `kept_messages` y las imágenes incrustadas huérfanas de Gmail (data/mail/LocalLimit.kt, `LocalLimitTest`)
- Añadir cuenta con botones grandes de Google, Microsoft, Yahoo y «Otra cuenta (IMAP)», desde Ajustes → Cuentas → Añadir y desde la pantalla de entrada; avisa de que Google dirá «app no verificada» (ui/account/SignInScreen.kt, ui/settings/AccountSettings.kt)
- IMAP: servidores rellenos solos para Yahoo, iCloud, GMX, web.de, AOL, Zoho, Fastmail, OVH, 1&1, T-Online y A1/aon; en otros se prueba imap.<dominio>; se comprueba la conexión antes de guardar; contraseña cifrada con el Keystore (data/imap/ImapConfig.kt)
- Yahoo: pantalla con los pasos para crear la contraseña de aplicación (y por qué su botón puede salir gris) y enlace a la seguridad de Yahoo (ui/account/ImapSetupScreen.kt)
- IMAP: en servidores sin MOVE, archivar y borrar copian el mensaje y borran el original; Enviados se guarda a mano porque SMTP no lo hace: 3 intentos, y se crea la carpeta si no hay (data/imap/ImapClient.kt, ImapMailRepository.kt `keepCopy`)
- Qué es texto y qué es archivo en un correo: los trozos de texto se juntan en orden (lo de antes y después de una foto, el pie de una lista); una imagen es un archivo salvo que el HTML la enseñe; un correo dentro de otro es un archivo .eml (data/mail/MessageTexts.kt, data/imap/ImapClient.kt `Content`, data/gmail/Attachments.kt)
- Lo traído a mano (fuera de lo que lista cada sincronización) sigue al servidor: en IMAP todo cada vez; en Gmail 150 y en Outlook 40 por sincronización completa, por turnos
- Outlook: los errores 429/500/502/503/504 de Microsoft se reintentan con espera (nunca en envíos ni borradores nuevos); Gmail espera y repite si Google limita las peticiones por minuto (data/graph/GraphApi.kt, data/gmail/GmailApi.kt)
- Ajustes de cada cuenta: nombre en listas, nombre para enviar (no en Microsoft), color (ocho o automático), foto (galería o la del proveedor, que se refresca cada pocos días), firma y frecuencia propia (ui/settings/AccountSettings.kt)
- Cuenta de Gmail → «Carpetas para sincronizar»: interruptor por etiqueta, Recibidos fijo; las apagadas siguen en el menú y se traen tirando de la lista; al salir, sincronización completa (ui/settings/AccountSettings.kt)
- Cuenta predeterminada (estrella en la lista, solo con varias): de ella salen los mensajes nuevos de la unificada; en una bandeja sale esa cuenta; al responder, la que recibió el mensaje (ui/settings/AccountSettings.kt)
- Quitar una cuenta borra sus mensajes, fotos, descargas y registros de push de este dispositivo (en el servidor no cambia nada) y la saca del push (CemailApplication.kt, data/auth/AccountRepository.kt)
- Un remitente cuyo nombre es otra dirección distinta de la real se muestra con la verdadera; el que llega solo con dirección toma el nombre de otros correos suyos (data/mail/RoomMailRepository.kt `honestSender`, Mail.kt)

## Bandeja y organización
- Bandeja unificada; Recibidos, Enviados, Borradores, Salida, Programados, Pospuestos, Destacados, Spam, Papelera, Archivo (ui/mail/MailApp.kt, ListScreen.kt)
- Etiquetas y subetiquetas (ui/mail/LabelSection.kt); tirar para actualizar; vaciar papelera y spam (en Outlook e IMAP)
- Gmail: abrir Archivo o tirar en él trae todo lo archivado desde la última vez (máx. 500; la primera, 50) aunque la etiqueta no se sincronice (`refreshArchive`, `after:`); aparecen también en la etiqueta, sin aviso
- No leídos: escalón 3D de la tarjeta (relleno algo más claro y un muro grueso debajo). Es intencionado, pedido expresamente: las franjas bajo esas filas no son un fallo
- Gestos izquierdo/derecho configurables (data/SwipeAction.kt); deshacer archivar, borrar y spam
- Posponer (SnoozeWorker.kt); silenciar conversación; darse de baja de listas (data/mail/Unsubscribe.kt)
- Menú lateral (☰): cuentas con su color y foto y «Todas» al final; tocar una cuenta no cierra el menú; la unificada solo tiene Recibidos y Destacados; contador de no leídos por carpeta y etiqueta, salvo Destacados y Papelera; entre paréntesis, los que hay en las subetiquetas de una etiqueta cerrada (cada correo cuenta una vez) (ui/mail/MailApp.kt)
- «Atrás» desde cualquier carpeta o etiqueta vuelve primero a Recibidos; desde la selección o la búsqueda, las cierra (ui/mail/MailApp.kt)
- Al cambiar de cuenta, carpeta o filtro, las filas salen y entran una a una y la lista vuelve arriba; al leer un correo y volver conserva su sitio (ui/mail/ListScreen.kt, MailMotion.kt)
- Lista en secciones Hoy, Ayer, Última semana y Antiguos, contraíbles y con recuento (no se agrupa al buscar); los fijados van arriba solo en Recibidos; tarjetas «por grupo» o «individuales» (ui/mail/ListScreen.kt)
- Fijar (estilo Spark): marca solo de este dispositivo; también la de posponer. Por eso van en la copia de seguridad y no se pierden al salir de la ventana (data/mail/SyncWindow.kt)
- Posponer ofrece +3 h, mañana 8:00, sábado 8:00 y lunes 8:00; el correo vuelve a Recibidos como no leído, con aviso, y se le dice también al servidor (ui/mail/MailViewModel.kt `SnoozeOption`, sync/SnoozeWorker.kt)
- Selección con pulsación larga y toque (insignia ✓ del diseño); barra con archivar, papelera, posponer, fijar, etiquetas (solo si alguna cuenta elegida es Gmail) y el sobre; con la selección activa no se desliza (ui/mail/ListScreen.kt)
- El sobre de la selección marca leído si todos están sin leer, no leído si todos leídos, y con mezcla lo que diga Ajustes → Mensajes → «Marcar la selección como…» (ui/mail/ListScreen.kt)
- Etiquetar varios correos a la vez: marca la etiqueta si todos la tienen; un toque la pone o quita a todos; con cuentas distintas salen agrupadas por cuenta. No se pueden crear etiquetas en la app (ui/mail/LabelsPopup.kt)
- Botón rápido sobre Redactar a elegir: filtro de no leídos (el de fábrica), de destacados, cambio de cuenta (solo con 2 o más; recorre «Todas» y cada una, con aviso de 2 s), búsqueda o ninguno; el filtro se apaga al cambiar de carpeta (ui/mail/QuickButton.kt)
- Estrella en cada fila (toque); filas con adjunto, hora, remitente en etiqueta (o texto) y vista previa de una línea limpia como la notificación (ui/mail/MailComponents.kt)
- Bandeja unificada: cada tarjeta lleva una media luna del color de su cuenta en la esquina (ui/mail/MailComponents.kt)
- Gestos de fábrica: derecha archiva, izquierda papelera. Acciones: archivar (o a Recibidos en Archivo, Papelera y Spam), papelera, leído/no leído, spam, destacar, posponer, nada. Corto, Normal y Largo piden 30, 45 y 60 % del ancho (data/SwipeAction.kt)
- Gestos: opción «Confirmar antes de actuar» (pregunta corta Sí/No) y tiempo de la barra Deshacer de 3, 5, 8 o 12 s (ui/settings/SettingsScreen.kt); para TalkBack cada fila ofrece sus dos acciones, dice si está sin leer o destacada (ui/mail/MailComponents.kt)
- «Cargar más» al final de cada lista trae 50 correos más antiguos del servidor (Gmail, Outlook, IMAP), que se quedan; con una búsqueda, ese botón pasa a «Buscar en el servidor» y sigue más atrás cada vez (ui/mail/ListScreen.kt, ui/mail/MailViewModel.kt)
- Pantalla ancha (desde 840 dp): lista y correo lado a lado, el abierto resaltado y «Elige un mensaje» si no hay; «Lista de mensajes» Izquierda/Derecha (a la derecha, menú y botones flotantes pasan al otro lado) (ui/mail/MailApp.kt)
- Ajustes en tableta: la columna pasa al lado o al centro arrastrando en el espacio vacío; flechas tenues a los lados dicen hacia dónde; se queda donde se deja (kit `Dockable`, `settingsDock` en data/SettingsRepository.kt)
- Si el servidor tiene error al sincronizar, la barra de abajo lo dice tras repetir una vez a los 4 s; solo sale si pides tú actualizar o se abre la app (ui/mail/MailViewModel.kt)

## Lectura
- Final del correo (ui/mail/ReaderEnd.kt): fundido sobre la píldora mientras queda correo; al final la tarjeta se acorta con el desplazamiento y acaba sobre la píldora (HTML y texto plano), sin la sombra 3D del cristal por fuera (como arriba; en Brutalista la tarjeta lleva la sombra dura y las esquinas de la píldora, sin recortar)
- HTML saneado, imágenes incrustadas, bloqueo de imágenes externas y de cualquier otra carga de red (data/gmail/HtmlSanitizer.kt, ui/mail/RichHtml.kt)
- Adjuntos (ui/mail/AttachmentViews.kt; no abre aplicaciones: `AttachmentFinder.isApp`), en caché por su posición en el mensaje, 30 días (data/mail/AttachmentCache.kt); guardar .eml y ver original; responder, a todos, reenviar
- Invitaciones .ics (parte text/calendar o adjunto; Gmail, Outlook, IMAP): tarjeta con título, fecha, lugar, X para cerrarla (vuelve al reabrir el correo) y «Añadir al calendario» (cualquier app, ACTION_INSERT + extra `com.celander.app.extra.ICS`); canceladas: aviso y, con Celander, «Abrir en Celander» (data/mail/Ics.kt, CalendarParts.kt, ui/mail/InviteCard.kt)
- Citas escritas en el texto (en, es, de; solo si no hay .ics): ML Kit Entity Extraction en el móvil, referencia la fecha del correo, la misma tarjeta con «Visto en el texto», máx. 2 (data/mail/Appointments.kt, TextDates.kt). Las fechas con mes en letra y año se leen en los tres idiomas aunque el correo se tome por otro (`namedMonths`). Las fechas numéricas son día/mes; sin año solo con barra (en alemán también «5.12.» y «5.12») y tras una palabra («on», «el», «am»…) o un día de la semana, o seguidas de una hora. Los tramos horarios dan inicio y fin (solo con señal de que son horas: «:», am/pm, «Uhr», «de las… a las…», «de la tarde»). Las líneas de horarios de apertura («Montag bis Freitag», «opening hours», «horario de atención»…) no se sugieren. Reglas: solo lo escrito por el remitente (sin citas ni firma); no pasado ni a más de ~400 días; una palabra de cita cerca o en el asunto, o las dos etiquetas «Datum:/Uhrzeit:» («Fecha/Hora», «Date/Time»); nada de facturas, ofertas, vencimientos; hora sin día, fuera; sin listas (List-Unsubscribe/List-Id), spam ni papelera; sin modelo, red o cabeceras no se muestra nada. Título = asunto sin Re:/Fwd:; sin tramo, +1 h; solo fecha = todo el día
- Abrir un correo (también desde su notificación o un widget) lo marca leído; «Marcar como no leído» está en el menú ⋮ (ui/mail/MailViewModel.kt `open`)
- Cabecera del lector: atrás, asunto y, debajo, remitente y fecha; un clip con el número de adjuntos baja la lista para abrir o compartir cada uno; el menú ⋮ lleva las demás acciones (ui/mail/ReadScreen.kt)
- Menú ⋮: Info (cuenta, remitente, fecha exacta, carpeta, etiquetas, adjuntos), Posponer, Destacar, Fijar, No leído, Etiquetas, Spam (en Spam lo saca), Guardar .eml, Cancelar suscripción y Silenciar (si el correo lo permite) (ui/mail/ReadScreen.kt)
- Barra inferior del lector con Responder, A todos, Reenviar, Archivar (o Entrada si no está en Recibidos) y Papelera, con su nombre bajo el icono (ui/mail/ReadScreen.kt)
- Bajo la cabecera, chips con la carpeta del correo (si no es Recibidos; abre esa carpeta) y sus etiquetas (abren el selector); solo el último tramo del nombre salvo que dos acaben igual; Outlook e IMAP solo enseñan la carpeta (ui/mail/ReadScreen.kt)
- Conversación: «N mensajes más en esta conversación» se despliega (lista de hasta 220 dp) y un toque abre cualquiera; el tuyo sale como «Tú» (ui/mail/ReadScreen.kt)
- Tarjeta de avisos sobre el texto solo si hay algo: «Vuelve…» de un pospuesto o «Imágenes remotas bloqueadas» con «Mostrar imágenes» (por correo, o siempre desde Ajustes) (ui/mail/ReadScreen.kt)
- Correos en modo oscuro: con tema oscuro el WebView oscurece el correo (los que traen modo oscuro propio lo usan; las fotos no); se apaga en Ajustes → Mensajes, y por correo con «Colores originales» (ui/mail/ReadScreen.kt)
- Zoom con los dedos en el correo (se abre ajustado al ancho), JavaScript desactivado, enlaces http/https/mailto/tel a la app del sistema; si el visor falla, aviso «No se puede mostrar este mensaje» en vez de cerrar la app (ui/mail/ReadScreen.kt `HtmlBody`)
- Al abrir un correo en el móvil, crece desde la tarjeta tocada y al cerrar se pliega a ella (en tableta no); el visor web se coloca tras la animación (520 ms) y se calienta al arrancar la app (ui/mail/MailMotion.kt, CemailApplication.kt)
- Cancelar suscripción en un toque: según el correo, petición directa («un clic»), abrir la página del remitente o preparar un mensaje; pide confirmación (ui/mail/ReadScreen.kt, data/mail/Unsubscribe.kt)
- Silenciar conversación: archiva el hilo y los mensajes nuevos de él; en Gmail y Microsoft (ui/mail/ReadScreen.kt)
- Los nombres de adjunto se enseñan sin caracteres invisibles que los den la vuelta (data/gmail/Attachments.kt)

## Redactar y enviar
- Para/Cc/Cco, selector de remitente, formato, adjuntos (ui/mail/ComposeScreen.kt); contactos del teléfono (data/mail/Contacts.kt)
- Todo envío pasa por la bandeja de salida y se queda en ella hasta que el servidor lo confirma: Message-ID propio (también en `X-Cemail-Id`), estado en la tabla `send_states`; tras un corte se pregunta al servidor antes de reenviar (Gmail; Outlook e IMAP solo pueden decir «sí»), y lo dudoso o fallido vuelve a Borradores con sus adjuntos y un aviso (data/mail/OutboxDelivery.kt, SendLogic.kt)
- Enviar más tarde (OutboxWorker.kt); deshacer envío 5-30 s (data/mail/Outbox.kt); un programado se reabre tal como se escribió
- Copia local de lo que se está escribiendo, a los 2 s de parar y al salir; se reabre si Android cerró la app (ui/mail/ComposeCopy.kt)
- La cita de una respuesta guardada se marca con fecha y huella del mensaje, nunca con un id local (data/mail/QuoteMark.kt)
- Borrador guardado sin conexión (Gmail, Outlook): se sube con la siguiente sincronización (data/mail/DraftUploads.kt, marca `owed` en data/mail/Outbox.kt). En IMAP los borradores escritos aquí viven solo en el móvil; el que dejó otra app en el servidor, al editarlo, enviarlo o tirarlo aquí, va a la papelera del servidor (data/imap/ImapMailRepository.kt `binOnServer`)
- Un borrador abierto y cerrado sin cambios no se reescribe; borradores en servidor y teléfono (sin la firma HTML, que vuelve al reabrir por la marca `data-cemail-signature`; los adjuntos se bajan del servidor al reabrir, ui/mail/MailViewModel.kt)
- Firmas HTML por cuenta, importables (data/gmail/SignatureHtml.kt)
- Firma por cuenta: texto, HTML pegado o importado de un .eml/.html; se añade una vez, bajo el cursor y sobre la cita, y sigue a la cuenta si cambias el «De» (ui/settings/AccountSettings.kt, ui/mail/ComposeScreen.kt)
- Destinatarios como píldoras con X (se forman con coma, espacio, Intro o al salir del campo); Retroceso recupera la última; nombre del contacto en vez de la dirección; las no válidas, en rojo (ui/mail/RecipientField.kt)
- Sugerencias de destinatarios (desde 2 letras, hasta 5) de los contactos del teléfono y de la gente que te escribió; el permiso de contactos se pide una sola vez, la primera vez que se escribe (ui/mail/ComposeScreen.kt, data/mail/Contacts.kt)
- Cc y Cco se abren con la flecha (o solos si ya traen algo); «De» es un desplegable con las cuentas cuando hay más de una; sin destinatario en Para o con una dirección mala no se envía y lo dice (ui/mail/ComposeScreen.kt)
- Barra de formato (negrita, cursiva, subrayado, cuatro fuentes, listas, quitar formato) solo mientras se escribe el mensaje; sale HTML con copia en texto plano, o texto plano si no hay formato (ui/mail/ComposeScreen.kt, RichHtml.kt)
- Los campos De, Para, Cc y Asunto quedan fijos y se encogen a una píldora (Para y Asunto) mientras se escribe o se desplaza; un toque en ella o volver arriba los abre; solo el mensaje se desplaza (ui/mail/ComposeScreen.kt)
- Adjuntar: clip, varios archivos, hasta 10 MB en total (Gmail rechaza 25 MB y los archivos crecen un tercio al codificarse); se quitan con la X; el autorrelleno de Android está apagado (ui/mail/MailViewModel.kt, ComposeScreen.kt)
- Responder va a Reply-To o al remitente; «A todos» copia a los demás menos a ti; un mensaje tuyo se responde a sus destinatarios; reenviar empieza hilo nuevo; el asunto no repite Re:/Fwd:/AW:/WG: (data/gmail/ReplyInfo.kt, ui/mail/ReadScreen.kt)
- Responder y reenviar citan el correo original tal cual (diseño e imágenes), con una X para quitarlo; sin HTML se cita en texto con «>» y la cabecera «El… escribió:» (ui/mail/ReadScreen.kt, ComposeScreen.kt)
- Papelera de la barra de arriba del editor: tira el texto y el borrador del que venía; «Atrás» guarda en Borradores (uno vacío se descarta); si algo de fuera pide abrir otra cosa mientras escribes, se guarda antes en Borradores (ui/mail/MailViewModel.kt)
- Enviar más tarde ofrece las mismas opciones que Posponer más fecha y hora propias (un momento pasado se mueve a 1 min); también se puede deshacer lo programado (ui/mail/ScheduleDialog.kt)
- Un envío que falla se reintenta cada 2 min hasta 30 min desde el primer intento y entonces vuelve a Borradores con aviso; el aviso al pulsar Enviar dice «Enviando mensaje» (data/mail/Outbox.kt `GIVE_UP_MILLIS`, `RETRY_MILLIS`)

## Búsqueda, avisos y accesos
- Búsqueda sin conexión con from: e is:unread (data/mail/Search.kt) y en el servidor
- Botón rápido sobre Redactar (ui/mail/QuickButton.kt)
- Notificaciones, una por correo y agrupadas por cuenta, con Leído, Posponer, Borrar (notify/); se quitan al leerse el correo aquí o en otro dispositivo; canal aparte «Problemas» (envíos fallidos, volver a entrar); texto sin HTML, enlaces ni marcas sueltas (notify/NotificationText.kt, también el resumen de la lista)
- 2 widgets (widget/Widgets.kt), 4 atajos, recibe «Compartir» y mailto:
- Búsqueda: todas las palabras, con el final de cada una opcional («fact» halla «factura»), sin mayúsculas ni acentos (un signo separa dos palabras: «covid-19»), más `from:`, `is:unread`, `is:starred`, `has:attachment`; no mira Papelera ni Spam (data/mail/Search.kt, Mail.kt)
- Notificaciones: no avisan con la app abierta, ni en la primera sincronización de una cuenta, ni de correos de más de 3 días; con varias cuentas dicen cuál; «Leído» y «Borrar» actúan sin abrir la app; hasta 8 y un resumen (notify/MailNotifier.kt)
- Un correo pospuesto que vuelve avisa con «De vuelta en tu bandeja» (hasta 5 a la vez); tocar un aviso abre ese correo o, con varios, la bandeja de la cuenta (notify/MailNotifier.kt)
- Avisos de problemas, en su canal: «Mensaje no enviado», «Puede que el mensaje no haya salido» y «Vuelve a entrar en…»; ese último se cierra solo cuando la cuenta funciona de nuevo (notify/MailNotifier.kt)
- Avisos al instante (Gmail y Microsoft): relé gratuito de Cloudflare que despierta el móvil por FCM y solo ve dirección e identificador; se renueva a diario; sin claves o Play Services no hace nada; IMAP no tiene (data/push/Push.kt, `push-worker/worker.js`)
- Ajustes → Notificaciones y sincronización: avisos al instante, notificaciones (aviso si Android las bloquea, notificación de prueba), comprobar cada 15 min, 30 min, 1 h, 2 h o manual, correos sincronizados y deshacer envío (ui/settings/SettingsScreen.kt)
- Segundo plano: comprobación con el intervalo más corto de las cuentas (mín. 15 min, 2 reintentos), cada minuto con la app a la vista, envío de la salida, despertar de pospuestos, renovación diaria de push y widgets (sync/, CemailApplication.kt)
- Widgets: «Recibidos» con los 15 más recientes de todas las cuentas (negrita si no leído, una barra del color de su cuenta; con una sola cuenta, del acento), cuántos sin leer, buscar (no cabe en uno estrecho) y redactar; «Herramientas» con redactar, Recibidos (contador sobre su icono, 99+), buscar y Destacados, que encogen con el widget; aspecto de los widgets de Celander (`com.ce.kit.widget`); se redibujan al cambiar la bandeja, el tema, el acento o el color de una cuenta (widget/Widgets.kt)
- Atajos del icono: Redactar, Recibidos, Buscar y Destacados, más «Redactar desde …» por cuenta (hasta 3, solo con 2 o más cuentas) (res/xml/shortcuts.xml, CemailApplication.kt)
- Cemail puede ser la app de correo predeterminada; atiende `mailto:` (asunto, texto, Cc, Cco) y «Compartir» de otras apps (archivos como adjuntos); nunca toma archivos de Cemail ni contactos (Launches.kt, AndroidManifest.xml)
- Cada petición de fuera (atajo, widget, notificación) cambia a la cuenta que toca y abre la carpeta, la búsqueda, el correo o el editor; lo que se estaba escribiendo se guarda antes en Borradores (ui/mail/MailApp.kt, Launches.kt)

## Ajustes y datos
- Apariencia (kit), mensajes, gestos, notificaciones, sincronización, imágenes, firma, cuentas
- Copia .zip manual (data/backup/Backup.kt); Diagnóstico y actualizaciones (kit)
- Modo de ejemplo solo en depuración (data/mail/DemoData.kt)
- Lista principal de Ajustes: Apariencia, Cuentas, Mensajes, Gestos, Notificaciones y sincronización, Actualizaciones, Copia de seguridad y, al final, Diagnóstico (orden común del kit); en tableta, la columna es movible (ui/settings/SettingsScreen.kt)
- Ajustes → Mensajes: imágenes externas siempre, correos en modo oscuro, agrupar por fecha, etiqueta del remitente, «Marcar la selección como…» y botón rápido (ui/settings/SettingsScreen.kt)
- Ajustes → Apariencia, además del kit: lado de la lista (solo en pantalla ancha) y tarjetas por grupo o individuales (ui/settings/SettingsScreen.kt)
- Copia de seguridad (.zip común): ajustes, firmas, idioma, lista de cuentas sin contraseñas, silenciados, fijados y pospuestos; las cuentas que faltan salen en «Cuentas por añadir» y las marcas esperan hasta 30 días a su correo (data/backup/Backup.kt)
- «Restaurar una copia» también está en la pantalla de entrada de un dispositivo nuevo (ui/account/SignInScreen.kt)
- Idiomas inglés, español y alemán según el sistema; si el móvil usa otro, el de reserva es el inglés (res/values*/strings.xml)
- Registro de actividad sin textos de correo ni direcciones, y informe de salud al final (tamaños, cuentas, correos y cambios pendientes) (CemailApplication.kt `Health.counts`, kit)
- Un fallo en trabajo sin pantalla nunca cierra la app: se guarda en el diagnóstico (CemailApplication.kt `appScope`)

## No tiene
VIP, horas de silencio, plantillas, respuestas rápidas, bloqueo con huella, copia automática, exportar PDF/imprimir, aceptar/rechazar invitaciones, crear evento o nota desde un correo, tile de ajustes rápidos, Wear OS. Tampoco crear, renombrar o borrar etiquetas, carpetas propias en Outlook o IMAP, ni avisos al instante en IMAP.

## Pruebas automáticas (2026-12-23)
`./gradlew :app:testDebugUnitTest` (285, sin emulador, 1-2 min). `Phone.kt` es el móvil: la base de datos de verdad (Robolectric), los archivos y lo que se le dice al usuario.
- **IMAP y SMTP** (`imap/`): `MailServer` levanta GreenMail en el PC, con TLS y su certificado; lo que hacen otras apps se hace con `web`. `RefusingSmtp` rechaza direcciones o corta la conexión tras recibir el correo. `ImapSyncTest`, `ImapMessagesTest` (correos raros, archivos), `ImapSendTest`, `ImapDraftsTest`, `ImapFoldersTest`, `StartTlsTest` (la contraseña nunca va sin cifrar).
- **Gmail** (`gmail/GmailServer`) y **Outlook** (`graph/OutlookServer`): su API en memoria, contestando a las peticiones HTTP de la app; pueden estar sin conexión, fallar o perder la respuesta.
- `SearchTest`, `BackupTest` (copia, restaurar y quitar una cuenta; `FakeKeystore`), `ComposeKeepingTest`, `OutboxDeliveryTest` y las de cada pieza.
- `androidTest` (8: migraciones, límite local, fechas): solo en el emulador, instaladas a mano con `adb -s emulator-5554`.
- Sin pruebas: las pantallas, los widgets, los avisos de Android y el servidor de avisos.

## Parece un fallo y no lo es
- Franjas bajo las filas sin leer: el escalón 3D de la tarjeta, pedido (ui/mail/MailComponents.kt)
- La fila se desliza y vuelve sola a su sitio: la acción se hace y la fila solo desaparece si el correo sale de la lista (`confirmValueChange` devuelve falso, ui/mail/MailComponents.kt)
- El menú ☰ no se abre deslizando desde el borde, solo con su botón (sí se cierra deslizando o tocando fuera), igual que en todas las apps Ce (ui/mail/MailApp.kt)
- Posponer deja el correo leído y sin «Deshacer»; vuelve como no leído. Marcar, destacar, fijar y etiquetar tampoco lo dan: solo archivar, borrar, spam, enviar y programar (ui/mail/MailViewModel.kt)
- Un mensaje enviado se queda en «Programados» hasta que el servidor confirma que lo tiene; no aparece en Enviados antes (data/mail/OutboxDelivery.kt)
- Un correo con HTML abre con la tarjeta vacía un instante y aparece con fundido; su fondo es blanco (o el oscuro del tema) a propósito, porque se escriben para página blanca (ui/mail/ReadScreen.kt)
- Sin imágenes externas no se carga nada de internet al abrir un correo: tampoco hojas de estilo ni tipos de letra, que también delatarían la apertura (ui/mail/ReadScreen.kt `blockNetworkLoads`)
- En el lector, el menú ⋮, los adjuntos y las etiquetas van en su propia ventana y el visor se oculta mientras hay un menú abierto, porque el WebView nativo se pinta encima de los menús de Compose (ui/mail/ReadScreen.kt)
- La lista y la barra de arriba llevan un hueco extra a la derecha y abajo para la sombra dura de Brutalista; no es un margen mal puesto (ui/mail/ListScreen.kt)
- No hay botón de actualizar: se tira de la lista hacia abajo, y el indicador solo sale cuando lo pides tú, no en las comprobaciones automáticas, y un toque háptico avisa al llegar al umbral (ui/mail/ListScreen.kt)
- Los correos de Papelera y Spam no salen en la búsqueda, ni en Destacados, ni como conversación de un correo (data/mail/Mail.kt `discarded`)
- La papelera sin contador de no leídos; Destacados tampoco lo lleva (ui/mail/MailViewModel.kt)
- «Cuenta predeterminada», «Orden de las cuentas» y el botón rápido «Cambiar de cuenta» solo existen con varias cuentas; «Lista de mensajes» y las flechas de mover Ajustes, solo en pantalla ancha (ui/settings/AccountSettings.kt, ui/mail/QuickButton.kt)
- «Silenciar» y la tarjeta «N mensajes más» no existen en IMAP, que no tiene conversaciones; las etiquetas solo existen en Gmail (data/imap/ImapMailRepository.kt)
- Sin la tarjeta de «Nombre para enviar» en Microsoft: Microsoft siempre envía con el nombre de su cuenta y el texto lo explica (ui/settings/AccountSettings.kt)
- La primera sincronización de una cuenta, y los correos de más de 3 días, no avisan aunque sean nuevos para el móvil; con la app abierta tampoco (CemailApplication.kt, data/mail/RoomMailRepository.kt)
- Las etiquetas desactivadas en «Carpetas para sincronizar» siguen en el menú: solo dejan de sincronizarse solas (ui/settings/AccountSettings.kt)
- Un borrador reabierto no trae su firma HTML dentro del texto: vuelve debajo, con la actual de la cuenta, y si se quitó con la X sigue quitada (ui/mail/ComposeScreen.kt)
- Un adjunto que es una aplicación (.apk y similares, aunque vengan disfrazados) no se abre desde el correo; se puede guardar con Compartir (data/gmail/Attachments.kt `isApp`)
- Las marcas de fijado y pospuesto de una copia restaurada tardan en aparecer hasta que la sincronización trae esos correos (hasta 30 días) (data/backup/Backup.kt)
- En Gmail no hay botón de vaciar la papelera ni el spam: exigiría acceso total al correo, y Gmail las vacía sola a los 30 días (data/mail/MailRepository.kt `canEmptyFolder`)
- El botón «Echar un vistazo con mensajes de ejemplo» solo existe en las compilaciones de depuración (ui/account/SignInScreen.kt)
