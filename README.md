# Phone Control

Lets Claude control your own Android phone: Claude -> server (MCP) -> Android app.

## 1. Server
Deploy this repo with the Dockerfile (Railway or any host that gives an https URL).
Set two different random secrets, 24+ characters, letters and digits only:

- `CONNECTOR_TOKEN`
- `PHONE_TOKEN`

## 2. App
On the phone, open this repo's **Releases**, download `PhoneControl.apk` and install it.
On Android 13+: App info > menu (three dots) > **Allow restricted settings**.
Enter the server URL and `PHONE_TOKEN`, enable accessibility, press **START**.

## 3. Claude
Customize > Connectors > Add custom connector, no sign-in, URL:

    https://YOUR-SERVER/mcp/CONNECTOR_TOKEN

That URL works like a password. Never share it or put it in the repo.

## Safety
- Claude can act only after START; the red STOP button ends it.
- Banking, payment, password, Play Store and Settings apps are blocked by keyword
  (`Blocklist.java`). The list is not guaranteed to catch every app.
- Password fields are not read or typed into.
- Screen contents (including notifications) pass through your server to Claude.

Screenshots need Android 11+; the rest needs Android 8+.
