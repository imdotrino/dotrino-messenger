// Bilingüe es/en (CONVENCIONES §9). Español neutro / tuteo, SIN voseo.
// Lenguaje llano (§9.1): contamos el beneficio, no cómo está hecho por dentro.
//
// El idioma lo MANDA <dotrino-topbar> (§5): él pinta el toggle ES/EN, lo persiste
// en localStorage 'dotrino.lang' y avisa con el evento 'dotrino-lang'. Esta app no
// tiene toggle propio ni clave propia: solo escucha y replica. `detectLang()`
// existe para arrancar con el MISMO idioma que resolverá el topbar, antes de que
// el componente monte (evita un parpadeo del copy).
import { ref, computed } from 'vue'

export const LANG_KEY = 'dotrino.lang'

/** @returns {'es'|'en'} */
export function detectLang () {
  try {
    const saved = localStorage.getItem(LANG_KEY)
    if (saved === 'es' || saved === 'en') return saved
  } catch (_) {}
  try {
    return (navigator.language || 'es').toLowerCase().startsWith('en') ? 'en' : 'es'
  } catch (_) {}
  return 'es'
}

export const lang = ref(detectLang())

/**
 * Lo llama App.vue al recibir 'dotrino-lang' del topbar.
 * @param {unknown} l
 */
export function setLang (l) {
  if (l === 'es' || l === 'en') lang.value = l
}

/** Textos del idioma activo: en el template, `{{ t.foo.bar }}`. */
export const t = computed(() => messages[lang.value])

/** Locale para fechas/horas (nombres de día y mes visibles en la lista). */
export const locale = computed(() => (lang.value === 'en' ? 'en-US' : 'es-EC'))

export const messages = {
  es: {
    boot: { loading: 'Cargando…' },
    store: {
      unreachable: 'No se pudo abrir tu almacén: lo que ves es el historial de este aparato.',
      vaultError: 'El respaldo en tu bóveda está fallando: lo que escribas se guarda aquí, pero no se está copiando.',
      retry: 'Reintentar'
    },

    // Qué cuenta está abierta. Lenguaje llano (§9.1): «cuenta», nunca «perfil
    // activo» ni «acta» ni «revocado».
    account: {
      switched: 'Estás usando otra cuenta. Tus contactos y tus conversaciones son los de esta cuenta; los de la anterior siguen guardados y vuelven si cambias a ella.',
      removed: 'Este dispositivo ya no pertenece a esa cuenta, así que aquí se cerró. Empiezas con una cuenta nueva en este dispositivo.',
      unpaired: 'Soltaste la bóveda. Esta cuenta sigue funcionando en este dispositivo, pero ya no se respalda ni se comparte con tus otros aparatos.',
      waiting: 'Tienes mensajes nuevos en tu cuenta «{name}».',
      open: 'Cambiar a esa cuenta',
      close: 'Cerrar el aviso'
    },

    topbar: {
      bell: 'Notificaciones y solicitudes',
      copyCode: 'Tu código para que te agreguen — tócalo para verlo con su QR',
    },

    sidebar: { title: 'Contactos', add: 'Añadir contacto' },

    // El "+" va en negrita entre las dos mitades del texto.
    empty: {
      title: 'Selecciona un contacto',
      before: 'Para empezar una conversación, elige a alguien de la lista, o pulsa',
      after: 'para añadir un contacto nuevo con su código.',
    },

    welcome: {
      tagline: 'Mensajes privados, de tú a tú',
      intro: 'Antes de empezar, dinos cómo te ven los demás.',
      label: 'Tu apodo',
      placeholder: 'ej. alicia_2024',
      helper: 'Puedes cambiarlo cuando quieras. No es único: quien te identifica de verdad es la llave que se queda en tu dispositivo.',
      submit: 'Continuar',
      info: 'Tu identidad se crea aquí mismo, en tu navegador. La llave que te identifica nunca sale de tu dispositivo.',
      link: '¿Cómo funciona la identidad? →',
    },

    add: {
      title: 'Añadir contacto',
      close: 'Cerrar',
    },

    list: {
      emptyBefore: 'Aún no tienes contactos.',
      emptyPress: 'Pulsa',
      emptyAfter: 'para añadir uno.',
      rate: 'Calificar',
      noMessages: 'Sin mensajes',
      processing: 'Abriendo un mensaje…',
      chats: 'Chats de WhatsApp',
      ownDevices: 'Tus aparatos',
      contacts: 'Contactos',
      ownDevice: 'Un aparato tuyo',
      ratingMine: 'Tu calificación',
      blocked: 'Bloqueado',
      ratingDerived: 'Calificación estimada a partir de tu red de confianza',
    },

    conv: {
      // Aviso de versiones (§14). En llano: se nombra la app, no el «protocolo».
      compat: {
        incompatible: 'Esta persona usa una versión del messenger que no encaja con la tuya. Puede que los mensajes no le lleguen. Si pueden, actualicen los dos a la última.',
        unknown: 'No se sabe qué versión del messenger usa esta persona: es anterior a la que lo dice. Si algo no llega, esa es la primera pista.'
      },
      back: 'Volver',
      rate: 'Calificar',
      online: 'en línea',
      offline: 'sin conexión · los mensajes esperan',
      chat: 'Por WhatsApp',
      ownDevice: 'Un aparato tuyo · lo que le mandes espera si está apagado',
      play: 'Reproducir',
      playFailed: 'Este teléfono no sabe abrir ese archivo',
      open: 'Abrir',
      close: 'Cerrar',
      openFailed: 'No hay ninguna app en este teléfono que abra ese archivo',
      emptyBig: 'Aún no hay mensajes',
      emptySmall: 'Saluda y empieza la conversación 👋',
      today: 'Hoy',
      newMessages: 'Nuevos',
      loadingOlder: 'Cargando mensajes anteriores…',
      showMore: 'Mostrar más',
      processing: 'Abriendo el mensaje…',
      yesterday: 'Ayer',
      attach: 'Mandar un archivo',
      photo: 'Foto',
      download: 'Descargar',
      reply: 'Responder',
      replyingTo: 'Respondiendo a',
      cancelReply: 'Cancelar respuesta',
      share: 'Compartir',
      shareUnavailable: 'Este navegador no puede compartir archivos',
      shareFailed: 'No se pudo compartir el archivo',
      saved: 'Guardado en Descargas',
      saveFailed: 'No se pudo guardar el archivo',
      fileMissing: 'Este archivo no está en este aparato y ningún aparato encendido lo dio. Se vuelve a pedir al abrir el chat.',
      fileAsking: 'Este archivo no está en este aparato: pidiéndolo a tus otros aparatos y a quien lo mandó…',
      fileIncomplete: 'Incompleto: llegaron {got} de {of}. No se puede abrir.',
      fileError: 'No se pudo mandar el archivo. Inténtalo de nuevo.',
      waits: {
        online: 'Es grande: sale cuando tu contacto se conecte',
        direct: 'Es grande: sale cuando tengan conexión directa (en la misma red funciona), o con un buzón en tu bóveda',
        version: 'Tu contacto usa una versión que no recibe archivos: sale cuando la actualice'
      },
      notice: {
        offline: 'Este archivo pesa {size}. Con tu contacto desconectado solo esperan archivos de hasta {limit}: saldrá cuando se conecte.',
        proxy: 'Este archivo pesa {size}. Por el servidor solo pasan archivos de hasta {limit}: saldrá cuando tengan conexión directa (en la misma red funciona). Con un buzón configurado en tu bóveda sale siempre.'
      },
      route: {
        noLimit: 'sin límite',
        upTo: 'hasta {size}',
        socket: { icon: '🖥', label: 'En este equipo' },
        direct: { icon: '⚡', label: 'Directa' },
        webrtc: { icon: '⚡', label: 'Directa' },
        turn: { icon: '🔁', label: 'Directa, con relevo' },
        proxy: { icon: '☁', label: 'Por el servidor' },
        offline: { icon: '⏳', label: 'Desconectado' }
      },
      placeholder: 'Escribe un mensaje…',
      send: 'Enviar',
      noDevices: 'Dotrino te escribirá aquí cuando responda a lo que pediste por correo. Después podrás contestarle.',
    },

    requests: {
      title: 'Solicitudes de contacto',
      vouched: 'avalado por tu red',
      stranger: 'desconocido',
      defaultMsg: 'Quiere agregarte como contacto',
      waiting: 'Esperando a que acepte tu solicitud',
      cancel: 'Cancelar solicitud',
      accept: 'Aceptar y agregar a contactos',
      dismiss: 'Descartar',
    },

    incoming: { newMessage: 'Mensaje nuevo' },
    // La burbuja de lo que está llegando: por dónde, cómo va y por qué no llega (arriving.js).
    transfer: {
      via: {
        socket: 'desde esta misma máquina',
        webrtc: 'por conexión directa',
        bluetooth: 'por Bluetooth',
        lan: 'por la red local',
        tunnel: 'por el túnel de quien lo manda',
        mailbox: 'por el buzón de tu perfil',
        proxy: 'por el servidor de Dotrino, en partes',
        cdn: 'desde otro de tus aparatos'
      },
      coming: 'Recibiendo un archivo {via}… {pct} %',
      comingShort: 'Recibiendo… {pct} %',
      asking: 'Dejó de llegar {via} ({pct} %): pidiendo lo que falta ({n} de 3)…',
      askingShort: 'Pidiendo lo que falta…',
      retrying: 'No bajó {via}: {why}. Te lo vuelve a mandar por otro camino…',
      retryingShort: 'No bajó; te lo reenvía…',
      failed: 'No llegó {via}: {why}.',
      failedShort: 'No llegó un archivo',
      why: {
        'mailbox-stalled': 'se quedó sin recibir nada',
        'mailbox-failed': 'no hubo conexión',
        gone: 'ya no estaba (caducó)',
        status: 'el servidor contestó con un error ({status})',
        'mailbox-bad-content': 'llegó dañado',
        'mailbox-bad-notice': 'el aviso venía incompleto',
        'parts-incomplete': 'faltaron partes: se cortó a mitad',
        'bad-part': 'una parte venía dañada',
        'resend-timeout': 'quien lo mandó no lo reenvió en 2 min',
        other: 'error {code}'
      }
    },

    // Qué está haciendo la app mientras se pone al día (al abrirla desde un aviso, o al volver la
    // conexión): sin esto no se ve nada hasta que llega el primer mensaje.
    sync: {
      connecting: 'Conectando…',
      reconnecting: 'Reconectando…',
      fetching: 'Buscando mensajes…',
      failed: 'No se pudo conectar. Los mensajes nuevos no llegan hasta que vuelva la conexión.'
    },

    // Solo en las apps NATIVAS (iOS y Android, CONVENCIONES §16): la PWA va delante y es la
    // fuente única de los textos, así que lo que solo existe allí también vive aquí.
    native: {
      welcomeInfo: 'Tu identidad vive en este teléfono. La llave que te identifica nunca sale de él.',
      noProfile: 'Este teléfono todavía no tiene un perfil de Dotrino. Créalo aquí mismo o adopta uno que ya tengas.',
      noIdentityApp: 'Tu perfil de Dotrino vive en la app «Identidad Dotrino». Instálala y vuelve aquí.',
      createProfile: 'Crear perfil',
      adoptProfile: 'Adoptar un perfil',
      needsSigner: 'Este teléfono no firma por tu cuenta, así que no puede enviar mensajes a tu nombre.',
      offline: 'Sin conexión: tus mensajes esperan y salen solos al volver.',
      scanTitle: 'Escanea su QR',
      cameraDenied: 'La app no tiene permiso para usar la cámara. Puedes elegir una foto del QR.',
      pickPhoto: 'Elegir una foto',
      rateTitle: 'Calificar a {name}',
      rateTrust: 'Confianza',
      rateAffinity: 'Afinidad',
      rateSave: 'Guardar',
      rateSaved: 'Calificación guardada',
      rateFailed: 'No se pudo guardar la calificación: {reason}',
      block: 'Bloquear',
      unblock: 'Desbloquear',
      blocked: 'Bloqueado',
      blockHint: 'No recibirás sus mensajes ni sus solicitudes. No se le avisa y no se publica: es solo tuyo.',
      blockedHint: 'No recibes sus mensajes ni sus solicitudes. Solo tú lo sabes.',
      pinnedNoBlock: 'A Dotrino no se le puede bloquear: por aquí te contesta lo que pides por correo.',
      blockFailed: 'No se pudo cambiar el bloqueo: {reason}',
      notifChannel: 'Mensajes',
      notifRequest: '{name} quiere agregarte',
      sealFailed: 'No se pudo cifrar el mensaje para esta persona: {reason}',
      fileTooBig: 'Este archivo pesa {size}. Desde la app se mandan archivos de hasta {limit}.',
      fileFailed: 'No se pudo mandar el archivo: {reason}',
      fileUnreadable: 'No se pudo leer el archivo elegido.',
      attachMedia: 'Fotos y videos',
      attachFiles: 'Archivos',
      requests: 'Solicitudes',
      pushTitle: 'Tienes mensajes nuevos',
      pushBody: 'Abre el messenger para leerlos.',
      pushArriving: '{name} te está enviando un archivo',
      pushArrivingBody: 'Abre el messenger para terminar de recibirlo.',
      pushMissing: 'Mensaje nuevo. Falta descargarlo.',
      pushRequest: 'Tienes una solicitud de contacto',
      waiting: 'Hay un mensaje nuevo que falta descargar. Aparece aquí en cuanto llegue.',
      waitingShort: 'Falta descargar un mensaje',
    },
  },

  en: {
    boot: { loading: 'Loading…' },
    store: {
      unreachable: 'Your storage could not be opened: what you see is this device’s history.',
      vaultError: 'The backup to your vault is failing: what you write stays here, but it is not being copied.',
      retry: 'Try again'
    },

    account: {
      switched: 'You are using a different account. These contacts and conversations belong to this account; the previous ones are still saved and come back if you switch to it.',
      removed: 'This device no longer belongs to that account, so it was closed here. You are starting with a new account on this device.',
      unpaired: 'You let go of the vault. This account still works on this device, but it is no longer backed up or shared with your other devices.',
      waiting: 'You have new messages in your account “{name}”.',
      open: 'Switch to that account',
      close: 'Dismiss'
    },

    topbar: {
      bell: 'Notifications and requests',
      copyCode: 'Your code for people to add you — tap to see it with its QR',
    },

    sidebar: { title: 'Contacts', add: 'Add contact' },

    empty: {
      title: 'Pick a contact',
      before: 'To start a conversation, choose someone from the list, or press',
      after: 'to add a new contact with their code.',
    },

    welcome: {
      tagline: 'Private one-to-one messages',
      intro: 'Before we start, tell us how others will see you.',
      label: 'Your nickname',
      placeholder: 'e.g. alice_2024',
      helper: 'You can change it any time. It is not unique — what really identifies you is the key that stays on your device.',
      submit: 'Continue',
      info: 'Your identity is created right here, in your browser. The key that identifies you never leaves your device.',
      link: 'How does identity work? →',
    },

    add: {
      title: 'Add contact',
      close: 'Close',
    },

    list: {
      emptyBefore: "You don't have any contacts yet.",
      emptyPress: 'Press',
      emptyAfter: 'to add one.',
      rate: 'Rate',
      noMessages: 'No messages',
      processing: 'Opening a message…',
      chats: 'WhatsApp chats',
      ownDevices: 'Your devices',
      contacts: 'Contacts',
      ownDevice: 'One of your devices',
      ratingMine: 'Your rating',
      blocked: 'Blocked',
      ratingDerived: 'Rating estimated from your trust network',
    },

    conv: {
      compat: {
        incompatible: 'This person runs a version of the messenger that does not match yours. Messages may not reach them. If you can, both update to the latest.',
        unknown: 'It is not known which version of the messenger this person runs: theirs is older than the one that says so. If something does not arrive, start there.'
      },
      back: 'Back',
      rate: 'Rate',
      online: 'online',
      offline: 'offline · messages will wait',
      chat: 'Via WhatsApp',
      ownDevice: 'One of your devices · what you send waits if it is off',
      play: 'Play',
      playFailed: 'This phone cannot open that file',
      open: 'Open',
      close: 'Close',
      openFailed: 'No app on this phone opens that file',
      emptyBig: 'No messages yet',
      emptySmall: 'Say hi and start the conversation 👋',
      today: 'Today',
      newMessages: 'New',
      loadingOlder: 'Loading earlier messages…',
      showMore: 'Show more',
      processing: 'Opening the message…',
      yesterday: 'Yesterday',
      attach: 'Send a file',
      photo: 'Photo',
      download: 'Download',
      reply: 'Reply',
      replyingTo: 'Replying to',
      cancelReply: 'Cancel reply',
      share: 'Share',
      shareUnavailable: 'This browser cannot share files',
      shareFailed: 'Could not share the file',
      saved: 'Saved to Downloads',
      saveFailed: 'Could not save the file',
      fileMissing: 'This file is not on this device and no device that is on gave it. It is asked for again when you open the chat.',
      fileAsking: 'This file is not on this device: asking your other devices and whoever sent it…',
      fileIncomplete: 'Incomplete: {got} of {of} arrived. It cannot be opened.',
      fileError: 'The file could not be sent. Try again.',
      waits: {
        online: 'It is large: it goes when your contact comes online',
        direct: 'It is large: it goes when you have a direct connection (on the same network it works), or with a mailbox in your vault',
        version: 'Your contact has a version that does not receive files: it goes when they update'
      },
      notice: {
        offline: 'This file is {size}. While your contact is offline only files up to {limit} can wait: it will go when they come online.',
        proxy: 'This file is {size}. Through the server only files up to {limit} go: it will go when you have a direct connection (on the same network it works). With a mailbox set up in your vault it always goes.'
      },
      route: {
        noLimit: 'no limit',
        upTo: 'up to {size}',
        socket: { icon: '🖥', label: 'On this computer' },
        direct: { icon: '⚡', label: 'Direct' },
        webrtc: { icon: '⚡', label: 'Direct' },
        turn: { icon: '🔁', label: 'Direct, through a relay' },
        proxy: { icon: '☁', label: 'Through the server' },
        offline: { icon: '⏳', label: 'Offline' }
      },
      placeholder: 'Write a message…',
      send: 'Send',
      noDevices: 'Dotrino will write to you here when it answers what you asked for by email. Then you can reply.',
    },

    requests: {
      title: 'Contact requests',
      vouched: 'vouched by your network',
      stranger: 'stranger',
      defaultMsg: 'Wants to add you as a contact',
      waiting: 'Waiting for them to accept your request',
      cancel: 'Cancel request',
      accept: 'Accept and add to contacts',
      dismiss: 'Dismiss',
    },

    incoming: { newMessage: 'New message' },
    transfer: {
      via: {
        socket: 'from this same machine',
        webrtc: 'over a direct connection',
        bluetooth: 'over Bluetooth',
        lan: 'over the local network',
        tunnel: "through the sender's tunnel",
        mailbox: "through your profile's mailbox",
        proxy: 'through the Dotrino server, in parts',
        cdn: 'from another of your devices'
      },
      coming: 'Receiving a file {via}… {pct}%',
      comingShort: 'Receiving… {pct}%',
      asking: 'It stopped arriving {via} ({pct}%): asking for what is missing ({n} of 3)…',
      askingShort: 'Asking for what is missing…',
      retrying: 'It did not download {via}: {why}. The sender is sending it again another way…',
      retryingShort: 'Did not download; being resent…',
      failed: 'It did not arrive {via}: {why}.',
      failedShort: 'A file did not arrive',
      why: {
        'mailbox-stalled': 'nothing more was coming',
        'mailbox-failed': 'there was no connection',
        gone: 'it was no longer there (it expired)',
        status: 'the server answered with an error ({status})',
        'mailbox-bad-content': 'it arrived damaged',
        'mailbox-bad-notice': 'the notice was incomplete',
        'parts-incomplete': 'parts were missing: it was cut off',
        'bad-part': 'a part was damaged',
        'resend-timeout': 'the sender did not resend it within 2 min',
        other: 'error {code}'
      }
    },

    sync: {
      connecting: 'Connecting…',
      reconnecting: 'Reconnecting…',
      fetching: 'Looking for messages…',
      failed: 'Could not connect. New messages will not arrive until the connection is back.'
    },

    native: {
      welcomeInfo: 'Your identity lives on this phone. The key that identifies you never leaves it.',
      noProfile: 'This phone has no Dotrino profile yet. Create it right here, or adopt one you already have.',
      noIdentityApp: 'Your Dotrino profile lives in the «Dotrino Identity» app. Install it and come back here.',
      createProfile: 'Create profile',
      adoptProfile: 'Adopt a profile',
      needsSigner: 'This phone does not sign for your account, so it cannot send messages in your name.',
      offline: 'Offline: your messages wait and go out on their own when you are back.',
      scanTitle: 'Scan their QR',
      cameraDenied: 'The app has no permission to use the camera. You can pick a photo of the QR.',
      pickPhoto: 'Pick a photo',
      rateTitle: 'Rate {name}',
      rateTrust: 'Trust',
      rateAffinity: 'Affinity',
      rateSave: 'Save',
      rateSaved: 'Rating saved',
      rateFailed: 'The rating could not be saved: {reason}',
      block: 'Block',
      unblock: 'Unblock',
      blocked: 'Blocked',
      blockHint: 'You will not get their messages or requests. They are not told and it is not published: it is only yours.',
      blockedHint: 'You do not get their messages or requests. Only you know.',
      pinnedNoBlock: 'Dotrino cannot be blocked: this is where it answers what you ask by email.',
      blockFailed: 'The block could not be changed: {reason}',
      notifChannel: 'Messages',
      notifRequest: '{name} wants to add you',
      sealFailed: 'The message could not be encrypted for this person: {reason}',
      fileTooBig: 'This file is {size}. From the app, files up to {limit} can be sent.',
      fileFailed: 'The file could not be sent: {reason}',
      fileUnreadable: 'The chosen file could not be read.',
      attachMedia: 'Photos and videos',
      attachFiles: 'Files',
      requests: 'Requests',
      pushTitle: 'You have new messages',
      pushBody: 'Open the messenger to read them.',
      pushArriving: '{name} is sending you a file',
      pushArrivingBody: 'Open the messenger to finish receiving it.',
      pushMissing: 'New message. Not downloaded yet.',
      pushRequest: 'You have a contact request',
      waiting: 'There is a new message still to download. It shows here as soon as it arrives.',
      waitingShort: 'A message still to download',
    },
  },
}
