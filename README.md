# simple-vc-web

Lets players use Simple Voice Chat from a web page even if they don't have the mod.

Each server that installs the plugin gets its own address, like `yourserver.simple-vc-web.com`.
Players without the mod get a code in chat. They open the link (or go to simple-vc-web.com and type
the code), pick "use my microphone" or "just listen", and they're in. Players with the mod don't
have to do anything.

## How it works

1. The first time a server starts, the plugin signs up at simple-vc-web.com and gets a name, a key and
   a tunnel token. The key is saved in `plugins/SimpleVCWeb/address.yml`. The hub only stores a hash of it.
2. The plugin starts cloudflared with that token. Cloudflare sends `yourserver.simple-vc-web.com`
   through the tunnel to the plugin's small web server on 127.0.0.1.
3. The Worker always shows its own copy of the voice page. It only passes `/ws` (the voice connection),
   `/code` and `/health` through to the server, and it rebuilds `/code` replies so a server can't
   show its own pages on our domain.
4. Codes are 8 letters. The first 2 are the server's tag.

## Credits

- QR code generator by Project Nayuki (MIT), in `plugin/src/main/java/com/simplevcweb/qr/`.
- Fonts: The Minecraft Ten font is for non-commercial use only.
- Not made by or connected to Mojang, Microsoft or the Simple Voice Chat people.
