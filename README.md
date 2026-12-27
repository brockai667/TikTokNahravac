# Nahrávač Hudba

Druhý nahrávač: Android appka (služba dostupnosti), ktorá nahrá video do TikToku, Instagramu alebo YouTube
a v editore k nemu pridá zvuk z knižnice. Balík `sk.brock.nahravac.hudba`, inštaluje sa vedľa pôvodného nahrávača.

Po inštalácii je **skúšobný režim zapnutý** (nič neposiela) a automatika vypnutá.

## Stav
Ešte nikdy nebežala na mobile. Panel zvuku (hľadanie, riadky, Use, hlasitosť) je napísaný naslepo.
Overené z mobilu sú len texty „Add sound“ a „Next“ v editore TikToku a kroky prevzaté z pôvodnej appky.

## Stavba
Vetva `hudba`, workflow `.github/workflows/hudba.yml`: testy, potom APK, vydanie `hudba-latest`.

## Feed
Adresa sa zadá v appke. Formát (verzia 1):

```json
{
  "version": 1,
  "enabled": true,
  "channels": {
    "mindblown": {"tiktok": "min.dblowndaily", "publish": {"tiktok": "phone", "youtube": "buffer"}}
  },
  "videos": [{
    "id": "mindblown-0001", "channel": "mindblown",
    "due": "2026-12-28T15:36:00+01:00", "expires": "2026-12-28T23:00:00+01:00",
    "video_clean": "https://.../clean.mp4", "video_full": "https://.../full.mp4",
    "sha256_clean": null, "sha256_full": null,
    "caption": {"tiktok": "Text popisu"},
    "dry": true,
    "sound": {"tiktok": {"query": "Názov Interpret", "title": "Názov", "artist": "Interpret",
      "added_volume": null, "original_volume": null, "required": false,
      "fallback": [{"title": "Iný názov", "artist": "Iný"}]}}
  }]
}
```
`dry` chýba = skúška. Mobil berie len siete, kde má kanál v `publish` hodnotu `phone`.

## Príkazy z adb
```
adb shell am broadcast -n sk.brock.nahravac.hudba/.ShellReceiver -a sk.brock.nahravac.hudba.<PRIKAZ>
```
`PLAN`, `RUN_NOW`, `SCREEN_LOG`, `AUTO_ON`, `AUTO_OFF`, `SET_FEED --es url https://...`,
`SOUND_TEST --es platform tiktok --es id <id>` (vždy bez odoslania).

## Denník
`Download/NahravacHudba/`: `log.txt`, `posted.jsonl`, snímky a stromy obrazovky. Logcat značka `NahravacHudba`.
