# Dotrino Messenger

> **Parte del ecosistema [Dotrino](https://dotrino.com).** Dotrino es un ecosistema de aplicaciones centradas en la privacidad de los datos: tu información es tuya, y las decisiones sobre ella también — qué compartes, con quién, cuándo y por qué. Sin anuncios, sin cookies, sin rastreo de datos, sin vender tu identidad a nadie.

## Filosofía

El eje del ecosistema **[Dotrino](https://dotrino.com)** es el **autohosteo** y el **control sobre la propia información**: qué comparto, cómo lo comparto y cuándo lo comparto.

### Manifiesto

> **Tu información, en tu servidor, bajo tus reglas.**
> Dotrino nace de una idea simple: lo que es tuyo, se queda contigo. Tú decides **qué** compartes, **cómo** lo compartes y **cuándo** lo compartes. Sin intermediarios, sin nubes ajenas, sin letra pequeña.
>
> Cada aplicación del ecosistema Dotrino vive donde tú quieras: tu propio servidor, tu propia infraestructura. Tus datos no viajan a empresas que los monetizan. Tú eres el dueño y el administrador. Compartes solo lo que eliges, con quien eliges, durante el tiempo que eliges.

### Tres pilares

> - **Qué comparto:** solo la información que decido exponer, nada más.
> - **Cómo lo comparto:** con el formato, el acceso y las condiciones que yo defino.
> - **Cuándo lo comparto:** en el momento que quiero, y lo retiro cuando quiero.
>
> Todo sobre infraestructura que tú controlas. Eso es autohosteo. Eso es soberanía digital.

---

App de mensajería P2P del ecosistema [Dotrino](https://github.com/imdotrino), en tres versiones (CONVENCIONES §16): la **PWA** (`src/`, en `messenger.dotrino.com`, va delante), **Android** (`android/`, Kotlin con vistas nativas) e **iOS** (`ios/`, SwiftUI). Las nativas usan [`dotrino-native`](https://github.com/imdotrino/dotrino-native) (submódulo `native/`): mismo protocolo sellado, mismo libro de contactos del perfil, el historial respaldado en la bóveda y reconciliado con el de la PWA, QR, camino directo por WebRTC y calificaciones. Los textos nativos salen de `src/i18n.js` (`node scripts/native-i18n.mjs`, que escribe también el `Localizable.strings` con el texto del aviso de iOS).

Las nativas están a la par de la PWA 0.5.2: **contactos por cuenta** (se le escribe a todos los aparatos de la tarjeta de perfil; `PeerBook` de `dotrino-native` ≥ 0.35.0 solo acepta la tarjeta firmada por el propio perfil), **Dotrino como contacto fijo** y el enlace **`#to=<llave>&nick=…&card=…`** del correo de feedback, que abre la app con la solicitud lista.

Avisos nativos: FCM en Android y **APNs directo en iOS** (el proxio ≥ 1.3.0 timbra sin contenido), con **el trino** de `dotrino-native` (`DotrinoRing`), también con la app abierta. La barra muestra el perfil activo como la web (nombre y avatar). Android en la prueba interna de Play (`com.dotrino.messenger`, misma llave de firma que Identidad Dotrino): [beta](https://play.google.com/apps/internaltest/4701700199204289743). iOS en TestFlight (App Store Connect `6819512068`, «Dotrino Messenger», grupo interno «Dotrino — equipo» con distribución automática).

```sh
cd android && dotrino-env run --ns claude -- ./gradlew --no-daemon :app:assembleRelease   # firmada con la llave de la app de identidad
cd android && ./gradlew :app:testDebugUnitTest                                            # el motor, con dos motores reales y sellado real
cd ios && xcodegen generate && xcodebuild -project Messenger.xcodeproj -scheme Messenger test
```

### Tus aparatos (PWA 0.9.0)

Además de tus contactos, el messenger enseña **tus otros aparatos** (los del acta de tu cuenta, menos los servicios y la maestra de la bóveda) en la sección «Tus aparatos», un hilo por aparato y sin solicitud de amistad: el acta ya dice que son tuyos. Así una consola de tu PC te manda una vista previa al teléfono:

```sh
dotrino-terminal send --file /ruta/preview.mp4 "Así queda el corte"   # agente ≥ 0.58.0
dotrino-terminal inbox --wait                                          # lo que contestas desde el teléfono
```

El sobre va sellado con la llave del aparato que lo manda (`@dotrino/identity/e2e` ≥ 0.140.0), y solo se acepta si esa llave es la que el acta le da a ese aparato (`@dotrino/profile/friends` ≥ 0.22.2, `who.own`). Audio y vídeo se reproducen dentro del chat (`<audio>`/`<video>`) y siguen descargándose como binario. Probado de punta a punta en `dotrino-test`: `npm run smoke:own-messages`. Las nativas (Android 19, iOS 9; siguen en 0.5.2 porque no mandan archivos) ya enseñan «Tus aparatos», contestan y reproducen el audio o vídeo que llega; el archivo se guarda en la carpeta de la app, no en el historial que va a la bóveda (`dotrino-native` ≥ 0.52.0).

> La **extensión de Chrome** que enseñaba el messenger encima de cualquier página vive ahora en su propio repo, [`dotrino-messenger-extension`](https://github.com/imdotrino/dotrino-messenger-extension), porque es otro producto: se instala aparte, se revisa aparte y tiene su propia promesa.

## PWA

- **Identidad compartida** con `id.dotrino.com` (mismas claves entre chat / chess / messenger).
- **Todo va sellado por el transporte** (`@dotrino/proxy-client` ≥ 0.25, `requireSealed`, CONVENCIONES §4.1): el proxio no ve ni el tipo de mensaje ni su contenido, tampoco el saludo. Sellar y abrir se delegan en la bóveda (`identitySealing`), y el sobre llega a todos los aparatos del contacto por su tarjeta de perfil. Quién escribió lo dice la llave que selló (`meta.senderEncPub`), comprobada contra la del contacto o la que su identidad anunció firmada.
- **Solicitudes de contacto = mensajes de control** (protocolo 2): canjear el código de otra persona le manda `CONTACT_REQUEST` a su bandeja; nadie es contacto de nadie hasta que acepta (`CONTACT_ACCEPT`). Ningún mensaje de la solicitud entra a un chat, y lo que mande alguien que no es tu contacto se descarta.
- **Transporte WebRTC-first** con fallback al proxy (`@dotrino/proxy-client` ≥ 0.4): los DMs viajan por `RTCDataChannel` entre peers cuando ambos están online (señalización por el propio proxy, STUN-only). Si el DataChannel aún no abrió o el peer está offline, cae automáticamente al proxy WS (con cola de 24h cuando el destinatario no está conectado). El switch token-vs-pubkey en `sendDM` decide la ruta: token conocido → `send([token])` (WebRTC eligible), sin token → `sendByPubkey([pubkey])` (cola offline).
- **Contactos compartidos** en el vault, **por cuenta**: un contacto se guarda por la llave de su perfil cuando su tarjeta lo prueba (firmada por esa llave y entregada por el propio aparato), y se le escribe a todos sus aparatos. Los contactos de antes, guardados por la llave de un aparato, pasan a su cuenta con el primer saludo que traiga la tarjeta.
- **Dotrino es contacto fijo** (`DOTRINO_ACCOUNT` en `src/stores/contactsStore.js`): no se puede quitar ni bloquear, y si falta se vuelve a poner. Por ahí contesta Dotrino lo que se pide por correo: el correo de `feedback.dotrino.com` trae un enlace `messenger.dotrino.com/#to=<llave>&nick=…` que, abierto con la cuenta de Dotrino, le manda la solicitud a quien escribió, y su messenger la acepta solo. Hasta que Dotrino escribe no se conoce ninguno de sus aparatos, y el campo de escribir sale apagado con el motivo.
- **Histórico compartido** en `store.dotrino.com` — visible desde la web y desde futuras apps en el mismo navegador. Con **cache local resiliente** (`localStorage.messenger_threads_cache_v1`): los hilos se hidratan al instante en cada refresh y los mensajes recibidos durante un bache del store remoto (cert caído, vault bloqueado, timeout) sobreviven al reload.
- **Cola offline 24h** del proxy, multi-instancia con fan-out (todas tus pestañas reciben el mismo DM).
- **Archivos** (0.7.0): el 📎 manda **cualquier archivo tal cual**, sin reducirlo ni recomprimirlo (el contenido del usuario no se toca), con el texto escrito como pie. Las imágenes de mapa de bits se ven en el chat; el resto sale como ficha con nombre, tamaño y un botón para descargarlo (siempre como binario: nunca se abre dentro de la app). Va dentro del `DM` sellado (`file: { name, mime, data, w, h }`) y el pilar lo parte (`@dotrino/proxy-client` ≥ 0.34.0). Se guarda en el almacén en su propio hilo (`file:<contacto>`) en trozos de 384 KB, para que entre en el respaldo de la bóveda.
- **Por dónde va cada contacto, y su tope**: la cabecera de la conversación enseña el camino de ahora (`routeTo` del pilar) con su límite: ⚡ directa · sin límite, 🔁 directa con relevo · sin límite, ☁ por el servidor · hasta 25 MB, ⏳ desconectado · hasta 8 MB (lo que espera en el proxio, en el `dotrino-content` de su cuenta, `websocket-proxy` ≥ 1.5.0). Si un archivo no cabe por el camino de ahora se dice al mandarlo, y la burbuja queda «esperando» hasta que haya conexión (o conexión directa). **Las versiones nativas (≤ 0.5.2) todavía no manejan archivos**: ven solo el pie.
- **Notificaciones Web Push** (`@dotrino/proxy-client` ≥ 0.5.1): aviso cuando llegan DMs con la app cerrada. Estándar Web Push + VAPID (sin SDK de Firebase, sin trackers). El push es un "timbre" **sin contenido**; el SW despierta, la app reconecta y `identify()` drena la cola cifrada. Activación opt-in desde **👤 Tu cuenta → Notificaciones**. Ver subsección abajo.
- **PWA**: instalable en móvil; sin cache.
- **Ranking integrado**: rating propio (★ oro) y derivado por endorsements firmados (★ azul).
- **Cuenta Google como almacén principal** (botón 👤 en topbar): el usuario inicia sesión con Google y sus claves/contactos/historial viven en su Drive (carpeta privada `appDataFolder`), disponibles en cualquier dispositivo donde entre con la misma cuenta. Los datos se cifran en el navegador con la contraseña personal del usuario (PBKDF2 600 000 iter + AES-256-GCM) antes de subir — Google solo ve bytes opacos. El localStorage local actúa como working copy offline-first; al conectar se merge con la versión remota.

### Notificaciones (Web Push)

Opt-in desde **👤 Tu cuenta → Notificaciones** (toggle). Al activar: pide permiso,
crea la `PushSubscription` (VAPID) y la registra en el proxy con un sobre firmado
por el vault (misma pubkey que `identify`). Cuando un contacto te escribe estando
la app cerrada, el proxy encola el DM **y** dispara un push "timbre" sin contenido;
el Service Worker lo recibe y, si no hay ventana visible, muestra una notificación
genérica. Al abrir, `identifyWithVault()` drena la cola cifrada.

Detalles de implementación:

- **Un solo Service Worker**: los handlers de push se inyectan en el SW de Workbox
  vía `workbox.importScripts: ['dotrino-push-sw.js']` (en `vite.config.js`).
  El archivo se sirve desde `public/dotrino-push-sw.js` (copia de
  `@dotrino/proxy-client/sw/`). **No** se registra un segundo SW.
- **Estado**: `src/services/notifications.js`, sobre `@dotrino/notifications` (panel,
  preferencias por categoría y Web Push). Tras cada `identify` se re-registra la
  subscription (los endpoints pueden rotar).
- **Privacidad**: el contenido nunca pasa por el push service (FCM en Android solo
  ve el metadato del timbre). No hay JS de terceros ni cookies.
- **iOS/iPadOS**: Safari solo permite Web Push si la PWA está **instalada** en la
  pantalla de inicio (el toggle avisa cuando no hay soporte). En Android/desktop
  funciona también en pestaña normal.
- **Proxy**: requiere `proxy.dotrino.com` con VAPID habilitado (ver el repo
  `dotrino-proxy`, `DEPLOY.md`).

### Configuración OAuth (para que el sync funcione)

El sync requiere un Google OAuth Client ID. Configurarlo:

1. **Crear el cliente** en [Google Cloud Console](https://console.cloud.google.com/) → APIs & Services → Credentials → Create OAuth client ID → Web application.
2. **Authorized JavaScript origins**: añadir `https://id.dotrino.com`, `https://store.dotrino.com`, `https://messenger.dotrino.com` y `http://localhost:5173` (dev).
3. **Scope** (en OAuth consent screen): solo `https://www.googleapis.com/auth/drive.appdata`.
4. **Habilitar** Google Drive API en el proyecto (Library → enable).
5. Copiar el Client ID al `.env.local`:
   ```
   VITE_GOOGLE_OAUTH_CLIENT_ID=xxxxxxxxxxxx-xxxxxxxxxx.apps.googleusercontent.com
   ```
6. Para el deploy: GitHub repo → Settings → Environments → `PRODUCTION` → secret `VITE_GOOGLE_OAUTH_CLIENT_ID`. El workflow lo inyecta en build.

El Client Secret **no se usa** (browser flow vía Google Identity Services).

### Desarrollo

```bash
npm install
npm run dev
```

### Build / Deploy

GitHub Pages auto-deploy en push a `main`. La PWA se sirve desde `messenger.dotrino.com`.
