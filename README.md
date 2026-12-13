# simple-vc-web

Lets players use Simple Voice Chat from a web page, so they don't need the mod.

Each server that installs the plugin gets its own address, like `yourserver.simple-vc-web.com`.
Players without the mod get a code in chat. They open the link (or go to simple-vc-web.com and type
the code), pick "use my microphone" or "just listen", and they're in. Players with the mod don't
have to do anything.

## What's in here

- `plugin/`: the Paper plugin (Java 21). Needs Simple Voice Chat on the server.
- `plugin/src/main/resources/web/index.html`: the voice page players see. One file, no build step.
- `hub/`: the Cloudflare Worker that runs simple-vc-web.com. It hands out server addresses and
  shows the voice page on every server's address.

## Building the plugin

```
cd plugin
./gradlew build
```

On Windows use `gradlew.bat build`. The jar ends up in `plugin/build/libs/`.

If Gradle can't find `voicechat-api 2.6.0`, change it in `build.gradle.kts` to the newest 2.x version
listed at https://maven.maxhenkel.de/repository/public/de/maxhenkel/voicechat/voicechat-api/

## Building the hub

```
cd hub
python3 build.py        # puts the voice page into dist/worker.js
node test/test.mjs      # runs the checks
```

To put it on Cloudflare, copy `wrangler.toml.example` to `wrangler.toml`, fill in your IDs, then:

```
npx wrangler deploy
npx wrangler secret put CF_API_TOKEN
npx wrangler secret put ADMIN_KEY
```

`CF_API_TOKEN` needs Account > Cloudflare Tunnel > Edit and Zone > DNS > Edit (only for your domain).
Never put it in `wrangler.toml`.

## How it works

1. The first time a server starts, the plugin signs up at simple-vc-web.com and gets a name, a key and
   a tunnel token. The key is saved in `plugins/SimpleVCWeb/address.yml`. The hub only stores a hash of it.
2. The plugin starts cloudflared with that token. Cloudflare sends `yourserver.simple-vc-web.com`
   through the tunnel to the plugin's small web server on 127.0.0.1.
3. The Worker always shows its own copy of the voice page. It only passes `/ws` (the voice connection),
   `/code` and `/health` through to the server, and it rebuilds `/code` replies so a server can't
   show its own pages on our domain.
4. Codes are 8 letters. The first 2 are the server's tag, so simple-vc-web.com knows where to send you.
   A code works once, and a player gets a new one every time they join.

## Credits

- QR code generator by Project Nayuki (MIT), in `plugin/src/main/java/com/simplevcweb/qr/`.
- Fonts: see `plugin/src/main/resources/THIRD-PARTY.txt`. The Minecraft Ten font is for
  non-commercial use only.
- Not made by or connected to Mojang, Microsoft or the Simple Voice Chat team.
