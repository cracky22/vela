# Vela-Protokoll v2 (Ratchet, Mehrgeräte, Padding)

Gilt für **1:1-Chats**. Gruppen und Status nutzen weiterhin das alte Hybrid-Verfahren (siehe „Bekannte Grenzen“).

## Bausteine
| Zweck | Verfahren |
|---|---|
| Identität (je Konto) | **Ed25519** (Signaturen) + **X25519** (DH). Ed25519 signiert `"vela-ik-bind-v1" ‖ X25519-Pub` (Bindung) und alle Prekeys. |
| Schlüsselvereinbarung | **PQXDH**: X25519-ECDH (3–4×) **+ ML-KEM-768** (FIPS 203), hybrid – bricht nur, wenn beide Verfahren fallen |
| Nachrichten | **Double Ratchet**: HKDF-SHA-256, HMAC-SHA-256-Kettenschritt, AES-256-GCM |
| Padding | Zufallsdaten, Aufbau aus dem Nachrichtenschlüssel abgeleitet (s. u.), Dateien: Padmé |
| Mehrgeräte | Eine Sitzung je Geräte-Paar, Nachricht wird je Gerät einzeln verschlüsselt (Fan-out) |

## Schlüssel
* **Konto**: `ik_sig` (Ed25519), `ik_dh` (X25519), `ik_bind`. Privat nur auf den Geräten (reist mit QR-Kopplung/Tresor/Backup im Identitäts-JSON unter `ik`).
* **Gerät**: `spk` (X25519, signiert, wird alle 7 Tage rotiert, alte 30 Tage zum Entschlüsseln behalten), `pq` (ML-KEM-768, signiert, „last resort“), `opk[]` (X25519-Einmal-Prekeys, Server gibt jeden nur einmal aus).
* Signaturen: `Ed25519(ctx ‖ id(4B BE) ‖ pub)` mit `ctx` = `vela-spk-v1` bzw. `vela-pqspk-v1`.

## Sitzungsstart (PQXDH)
```
DH1 = X25519(IK_A.dh, SPK_B)   DH2 = X25519(EK_A, IK_B.dh)   DH3 = X25519(EK_A, SPK_B)   [DH4 = X25519(EK_A, OPK_B)]
(CT, SS) = ML-KEM-768.Encaps(PQ_B)
SK = HKDF-SHA256(salt = 0³², ikm = 0xFF³² ‖ DH1 ‖ DH2 ‖ DH3 ‖ [DH4] ‖ SS, info = "vela-pqxdh-v1", 32)
AD = "vela-ad-v1" ‖ userA(16) ‖ devA(8) ‖ IK_A.dh ‖ userB(16) ‖ devB(8) ‖ IK_B.dh
```
Alice prüft vorher: Identitätsbindung, SPK- und PQ-Signatur, und **pinnt** `ik_sig/ik_dh` (Trust-on-first-use). Ändert sich die Identität, bricht das Senden mit „Sicherheitsschlüssel geändert“ ab, bis der Nutzer bestätigt.

## Double Ratchet
```
KDF_RK(rk, dh)  = HKDF(ikm = dh, salt = rk, info = "vela-dr-rk-v1", 64) → (rk', ck)
KDF_CK(ck)      = (HMAC(ck, 0x02), mk = HMAC(ck, 0x01))
(key32, iv12, padKey32) = HKDF(mk, info = "vela-dr-mk-v1", 76)
Header = DH-Pub(32) ‖ PN(4) ‖ N(4);   AEAD-AAD = AD ‖ Header ‖ Nachrichten-ID
```
Alice nimmt `SPK_B` als erstes Ratchet-Schlüsselpaar von Bob. Übersprungene Schlüssel: max. 1000 je Kette, 2000 gespeichert. Entschlüsselung arbeitet auf einer Kopie – bei Fehlern bleibt der Zustand unverändert. Bis zur ersten Antwort trägt jedes Paket den Prekey-Kopf (Typ 3); danach Typ 2.

**Paket** = `Typ(1) [‖ IK_A.dh(32) ‖ EK_A(32) ‖ spkId(4) ‖ opkId(4) ‖ pqId(4) ‖ KEM-CT(1088)] ‖ Header(40) ‖ AES-GCM(Ciphertext ‖ Tag)`.
**Umschlag** (Server speichert ihn wie bisher): `{"v":2,"d":"<Absender-Gerät>","e":{"<Gerät>":"<Paket base64>",…}}`.

Es gibt **keine Signatur je Nachricht** mehr (wie bei Signal): Authentizität kommt aus der Schlüsselvereinbarung + AEAD; das ist auch abstreitbar (deniable).

## Padding
Klartext = `Vorspiel (0–63 Byte Zufall) ‖ Länge(4) ‖ Nutzdaten ‖ Zufall`. Länge des Vorspiels und ein Zusatz von 0–3 × 64 Byte stammen aus `HKDF(padKey, "vela-pad-layout-v1")` – das „Muster“ kennt nur, wer den Nachrichtenschlüssel hat. Gesamtgröße wird auf Stufen (256 B … 128 KiB, danach 16-KiB-Schritte) aufgefüllt. Dateien werden auf die **Padmé-Länge** mit Zufallsdaten aufgefüllt (≤ 12 % Mehrgröße); die echte Länge steht (`size`) nur in den verschlüsselten Metadaten, `psize` ist die aufgefüllte Länge. Der Server sieht nur die gestufte Größe.

## Mehrgeräte
* `users.web_access` (Standard **0** für neue Android-Konten, 1 für Web-Registrierung und bestehende Konten – niemand wird ausgesperrt). Nur die Android-App darf es ändern (`PUT /api/me/web-access`). Aus → alle Web-Sitzungen und Web-Geräte werden sofort gelöscht, Web-Sockets getrennt.
* Plattform kommt aus dem Header `X-Vela-Client: android` (sonst `web`); Web-Login/-Registrierung/-Kopplung ohne Freigabe → 403.
* Jede Sitzung hat höchstens ein Gerät (`POST /api/devices`, `POST /api/devices/bind` bei erneutem Login). Sender holt `GET /api/devices/list/{uid}`; fehlt ein Gerät im Umschlag, antwortet der Server **412** und der Client verschlüsselt neu.
* Eigene weitere Geräte bekommen eine Kopie (Sync). Einmalansichten gehen **nur** an Android-Geräte des Empfängers (der Server lehnt andere Umschläge ab); das Web zeigt „nur in der Android-App sichtbar“, kann aber senden.
* Neue Geräte lesen nur Nachrichten **ab ihrer Anmeldung** (Forward Secrecy – alte Schlüssel gibt es nicht mehr).

## Live-Typing
Vorschau-Schlüssel werden bei jedem DH-Schritt aus dem Root-Key abgeleitet (`vela-preview-v1`), nicht je Tastendruck geratscht – schwächere Forward Secrecy nur für die flüchtige Vorschau.

## Bekannte Grenzen
1. **Gruppen/Status** bleiben beim alten Verfahren (RSA-OAEP + ECDSA, kein Ratchet, nicht post-quantum). Der nächste Schritt wäre Fan-out über die Paar-Sitzungen (Gruppen) bzw. Sender Keys.
2. **Lokaler Verlauf ist Pflicht**: jede Nachricht lässt sich nur einmal entschlüsseln. Verliert ein Gerät seinen Speicher (App-Daten löschen, Browserdaten, Cache-Epoche des Admins), sind diese Nachrichten weg.
3. **Wiederherstellungsschlüssel/Backup** enthalten die neue Identität nur bei Konten, die ab jetzt registriert werden. Bei Altkonten: neue Geräte per QR von einem Gerät koppeln, das die Identität hat.
4. Die Web-Sperre prüft nur den (vom Client gesetzten) Header – sie ist eine Richtlinie, keine kryptografische Grenze. Kryptografisch erzwungen ist nur: Einmalansicht-Pakete existieren nur für Android-Geräte.
5. Screenshot-Sperre (FLAG_SECURE) hält System-Screenshots/Aufnahme auf, aber weder eine zweite Kamera noch gerootete Geräte.
