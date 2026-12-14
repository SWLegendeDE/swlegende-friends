# SWLegende Friends (Velocity + Minestom Lobby GUI)

Professionelles, netzwerkweites **Friend-System** für **Velocity Proxy (3.4+)** und **Minestom 26.3 Lobbys**.

## Features
- **Spielerkopf in der Lobby-Hotbar (Slot 8)**:
  - Zeigt automatisch den **eigenen Skin** des Spielers mit dem lila Namen **Friends**.
  - **Rechtsklick**: Öffnet das 54-Slot **Freundemenü** (GommeHD-Stil).
  - **Spieler anhitten (Linksklick)**: Sendet dem angehitteten Spieler direkt eine Freundschaftsanfrage (oder nimmt eine offene Anfrage sofort an!).
- **54-Slot Freundemenü-GUI**:
  - Online-Freunde mit eigenem Skin-Kopf, aktuellem Server & Status; Offline-Freunde mit Schädel-Icon & Zuletzt-Online-Zeit.
  - Klick auf einen Freund öffnet das **Optionen-Menü** (**Nachspringen**, **Nachricht schreiben**, **Freund entfernen**).
  - **Sortierung** (Trichter: Online zuerst / Alphabetisch / Zuletzt gesehen), **Anfragen-Tab** (Linksklick = Annehmen, Rechtsklick = Ablehnen), **Online-Filter**, **Status** und **Einstellungen-Menü** (Anfragen, Nachspringen, Online-/Offline-Meldungen, Private Nachrichten).
- **Netzwerkweite Befehle (ohne Permission für alle Spieler)**:
  - `/friend` (`/f`, `/friends`, `/freunde`) — Öffnet das Freundemenü
  - `/friend add|accept|deny|remove|list|requests|jump|msg|status|toggle`
  - `/msg <Spieler> <Nachricht>` & `/r <Nachricht>` — Private Freundes-Nachrichten über alle Server hinweg
- **SQLite & MySQL/MariaDB** Support (teilt sich auf dem Live-Server automatisch die MySQL-Datenbank).
