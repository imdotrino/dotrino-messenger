# Notas para App Review — Dotrino Messenger (iOS)

Texto del campo **Notes** de «App Review Information» en App Store Connect. Todavía no hay vídeo:
el repo no tiene `ReviewRecordingUITests`. Para probar los mensajes hace falta una segunda persona;
no hay cuenta de demostración en el repo, así que se ofrece a pedido.

```
1. PURPOSE AND AUDIENCE
Dotrino Messenger is end-to-end encrypted one-to-one messaging, for anyone who wants to talk with the
people they choose. No phone number or email. Part of Dotrino, open-source (MIT) apps built around
the privacy of the user's data.

2. HOW TO ACCESS THE MAIN FEATURES
- First launch: "Create profile" makes a Dotrino profile on the phone (a key pair; no email, no
  password). "Adopt a profile" uses one the user already has. Then type a nickname and tap
  "Continue".
- "Add contact" (+): "By code" (type the 6-character code or "Scan their QR"), "My code" (your code
  and QR), "Nearby" (people next to you with the same screen open). A request must be accepted.
- Requests appear on top of "Contacts": "Accept and add to contacts" or "Dismiss".
- Tap a contact to write. "Send a file" attaches a photo or file. "Rate" and "Block" are private.
- A contact named "Dotrino" is pinned: it is where we answer what the user asked us by email.
- Testing a conversation needs a second person with the app on another device. A demo contact is
  available on request.
- The button with two speech bubbles in the top bar opens "Share and feedback": our Discord, report
  a bug, share the app.

3. EXTERNAL SERVICES
- Apple Push Notification service, to say new messages are waiting. It carries no content.
- proxy.dotrino.com and proxy2.dotrino.com, our own open-source relays, when the two devices are not
  connected directly. End-to-end encrypted: the relays cannot read it. When possible messages go
  directly between the devices (WebRTC, same Wi-Fi or Bluetooth).
- rep.dotrino.com, our own registry, for the private contact ratings.
- profile.dotrino.com, vault.dotrino.com and id.dotrino.com: our own profile pages.
- A relay or storage the user set up in their own vault, if any.
No third-party analytics, advertising, payment or AI services. No tracking.

4. PAYMENTS
None. No in-app purchases, no subscriptions, no donations, and no links to any. The app only opens
our own profile pages inside it, and they show no payment options inside the app.

5. PERMISSIONS
- Camera: to scan the QR code of the person the user wants to add.
- Bluetooth: to find people nearby who want to add the user, and to talk directly to contacts who
  are next to them.
- Local Network: to find people on the same network who want to add the user, with no code.
- Notifications: the system prompt, for new message alerts.

6. REGIONAL DIFFERENCES
None. Same in every region, in Spanish and English.

7. REGULATED INDUSTRY / THIRD-PARTY MATERIAL
Not applicable. The app ships no content: it shows only what users write to each other. All code is
our own (MIT).
```
