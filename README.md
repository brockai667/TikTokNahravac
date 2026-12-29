# TikTok Nahrávač

Malá Android appka (Kotlin, obyčajné Views), ktorá nahráva videá z faceless fabrík na TikTok priamo z telefónu (natívny upload) namiesto Buffera. Appka sa **raz naučí postup nahrávania** (ty ho raz urobíš rukou) a potom ho za teba zopakuje pre každý kanál. Účet kanála v TikToku prepína sama.

## Čo robí (0.6.6)

- Pre každý kanál z `app/src/main/assets/channels.json` (Plain Sight, Suddenly Rich, ColdCaseDaily, MindBlownDaily, BrainHeist, Curio ORBIT, od 0.6.4 aj Quick Question = chat reely na účte @unexplained_daily – všetky účty sú prihlásené v jednom TikToku) načíta najnovšie diely z fabriky.
- Jedno veľké tlačidlo **▶ Nahrať N videí na TikTok**: pre každý kanál stiahne najnovší diel (obal + video) do galérie (`DCIM/TikTokNahravac`, video je najnovšie), v TikToku prepne na správny účet a prehrá naučený postup: + → Upload → prvé video → Next → (obal) → popis → Post.
- Hlavička ukazuje nájdený balík TikToku a stav služby dostupnosti.
- **Obal:** spolu s videom appka do galérie uloží aj obal epizódy (`<názov>-cover.jpg`, obrázok z fabriky; keď chýba, snímka z videa v čase 1 s). Obal sa ukladá vždy **pred** videom, takže najnovší obrázok je obal a najnovšia vec celkovo je **video**.
- **Nočné nahrávanie (od 0.6.0):** ak ho zapneš, telefón sa v nastavený čas (predvolene 4:00) sám rozsvieti, odomkne tvojím PINom, nahrá nové diely a zase sa zamkne. Pozri nižšie.
- **Po nahrávaní (od 0.6.2)** appka TikTok zavrie: počká, kým TikTok video odošle (priebeh „45 %“ zmizne, najviac 3 min ručne / 1 min v noci – ak stále odosiela, nechá ho bežať a len prejde na plochu), potom plocha → posledné aplikácie → **Zavrieť všetko** (zavrie aj ostatné appky v zozname; keď sa tlačidlo nenájde, len plocha) → ukončenie TikToku na pozadí. Nočný beh to robí pred zamknutím a výsledok noci má riadok „Zavretie TikToku: …“.
- **Okná „Allow / Don't allow“ (od 0.6.2):** počas nahrávania appka každé okno povolení (TikTok aj systémové) zamietne – ťukne na Don't allow / Deny / Nepovoliť (inak Not now), ale len keď je v tom istom okne aj tlačidlo Allow/Povoliť, a nikdy na zamknutej obrazovke. Každé nové okno zapíše do diagnostiky („Zamietnuté okno povolení: nadpis“).
- **Od 0.6.3:** v okne TikToku stačí ako náprotivok aj tlačidlo **Open settings / Otvoriť nastavenia** (napr. okno kontaktov „Open settings / Don’t allow“ → Don't allow). Nočné odomknutie si poradí so Samsung **ochranou pred náhodným dotykom** (v tme: zámok v kruhu) – vytiahne zámok z kruhu (najviac 3 ťahy rôznymi smermi), počas odomykania drží obrazovku zapnutú a v riadku „Diag:“ je „ochrana: áno/nie“. Rovnako to robí „Vyskúšať odomknutie“ – dá sa vyskúšať v tmavej miestnosti.
- **Ticho a zhasnutie (od 0.6.5):** kým appka nahráva (v noci aj cez veľké tlačidlo), je telefón ticho – médiá, notifikácie a systémové zvuky idú na nulu. V noci už pred rozsvietením obrazovky a hlasitosť sa vráti **až 3 minúty po zavretí TikToku a zhasnutí telefónu** (TikTok vtedy ešte posiela notifikácie; keď telefón zoberieš, vráti sa hneď). Do 0.6.4 sa vracala skôr, takže TikTok na konci hral nahlas. Každú sekundu sa kontroluje, či médiá niečo znova nezosilnilo. **Budíka sa appka nedotkne** a zvonenie hovorov nestišuje (na telefónoch, kde sú notifikácie a zvonenie jedna hlasitosť, telefón počas behu len vibruje). Výsledok noci príde ako tichá notifikácia. Na konci telefón zhasne a zamkne sa, appka to overí a prípadne zopakuje; vo výsledku noci je riadok „Koniec: zvuk vypnutý · telefón zhasol“. Po ručnom nahrávaní zhasne o 10 s (30 s, ak sa niečo nepodarilo), pokiaľ na karte neťukneš na **Nechať zapnutý** alebo neotvoríš inú appku. Úplne vypnúť telefón appka nemôže – ráno o 4:00 by sa už nezobudil. Keby appka počas noci spadla, telefón ostane ticho a hlasitosť sa vráti, až keď appku otvoríš, telefón reštartuješ alebo sa začne ďalší nočný beh (od 0.6.6).
- **Aktualizovať** (tlačidlo v hlavičke, od 0.6.2): porovná appku s vydaním `latest` (`version.txt`), novšiu verziu stiahne a spustí inštaláciu (prvýkrát treba povoliť inštaláciu z tejto appky). Keď to zlyhá, otvorí odkaz na APK v prehliadači.
- **Posledné stiahnutie** – riadok pod tlačidlom: názov, veľkosť, priečinok, dĺžka a odkiaľ je obal, ako ich vidí galéria. **Otvoriť galériu** otvorí naposledy stiahnuté video.

## Inštalácia APK

Od 0.6.2 stačí v appke ťuknúť na **Aktualizovať**. Ručne (alebo prvýkrát):

1. Na telefóne otvor stránku Releases repozitára (napr. cez appku GitHub) a stiahni `app-debug.apk` z vydania **latest**.
2. Povoľ inštaláciu z neznámych zdrojov pre aplikáciu, z ktorej inštaluješ, a APK nainštaluj (ide ako aktualizácia cez staršiu verziu – podpisový kľúč je pevný, `app/debug.keystore`, verejný „debug“ kľúč, nie tajomstvo).

APK sa buduje automaticky (GitHub Actions, `.github/workflows/build.yml`) pri každom pushi do `main`; zároveň sa vydanie `latest` nahradí novým súborom.

## Zapnutie služby dostupnosti

Služba je predvolene **vypnutá** a sama nič nerobí; v TikToku ťuká len keď to spustíš v appke.

1. V appke ťukni na **Nastavenia dostupnosti** (alebo: Nastavenia → Dostupnosť → Nainštalované aplikácie) a zapni **TikTok Nahrávač**.
2. Android 13+: ak je prepínač sivý („Obmedzené nastavenie“), choď do Nastavenia → Aplikácie → TikTok Nahrávač → ⋮ (vpravo hore) → **Povoliť obmedzené nastavenia** a skús znova.

## Používanie

Stačí jedno tlačidlo **▶ Nahrať N videí na TikTok** (úplne hore). N = počet kanálov, ktorých najnovší diel ešte nie je nahratý. Po ťuknutí appka skontroluje službu a TikTok, obnoví zoznamy kanálov a:

- ak nie je čo nahrať, ukáže „Nie je čo nahrať“,
- ak ešte nie je naučený postup, ponúkne jeho naučenie na prvom čakajúcom diele (raz, pozri nižšie),
- inak pre každý čakajúci kanál: stiahne diel → prepne účet → otvorí TikTok na domovskej stránke → prehrá postup → po Post počká 20 s a označí diel ako nahratý.

Vľavo je karta „▶ kanál: krok N/M“ s tlačidlom **Stop** (okamžite zastaví všetko). Kartu môžeš presunúť ťahaním za text.

### Prvé spustenie: čo sa appka naučí

1. **Prepnutie účtu – len ak treba.** Appka otvorí Profil a prečíta meno účtu v hlavičke. Ak je to už správny účet, nič neprepína. Inak skúsi sama: tlačidlo „Switch account“ hore, ťuk na meno aktuálneho účtu (otvorí zoznam účtov) a v zozname ťukne na účet kanála. Ak nič z toho nezaberie, karta napíše **„Prepni účet na @… – appka sa to raz naučí“**: prepni účet rukou (napr. ☰ → Settings and privacy → … → Switch account → účet). Ťuk na účet kanála cestu uloží (`filesDir/switch.json`) a nabudúce ju appka prejde sama.
2. **Nahratie – raz.** Keď karta ukáže **„● Učím sa…“**, urob rukou: **+** → **Upload** → **PRVÉ (najnovšie) video** → **Next** … (voliteľne Edit cover → pridať z galérie → PRVÝ obrázok = obal → Save) → **ťukni do poľa popisu** (appka popis vloží sama, nič nepíš) → **Post**. Ťuk na Post postup uloží (`filesDir/macro.json`) a video sa uverejní.
   - Appka zachytáva každý dotyk (ťuk, podržanie, potiahnutie) a hneď ho pošle ďalej do TikToku – ťukaj pokojne, len o chlp pomalšie.
   - Na karte: **Späť** = tlačidlo späť (zapíše sa ako krok), **Hotovo** = uložiť skôr (bez Post), **Zrušiť** = zahodiť. Systémové gesto späť sa nezapisuje – použi Späť na karte.
   - Písanie na klávesnici sa nezapisuje, ťuky do iných appiek a systémových okien tiež nie.

Učenie sa dá spustiť aj ručne: pri diele **Viac možností** → **Naučiť postup na tomto diele** (kým postup nie je naučený), inak dlhé podržanie **Nahrať automaticky**. **Zobraziť postup** ukáže kroky (aj prepnutie účtu), **Zmazať postup** zmaže oba – appka sa ich naučí znova. Postupy zo starších verzií (pred 0.4.0) sa nenačítajú, treba ich raz naučiť znova.

### Ako appka prehráva

- Pred každým krokom počká, kým obrazovka TikToku vyzerá ako pri učení (aspoň 40 % textov z „podpisu obrazovky“, najviac 15 s; po výbere videa 30 s).
- Prvok hľadá podľa presného textu (napr. „Next“, „Post“) a ťukne do jeho stredu; ak text nemá, ťukne na zaznamenané miesto. Zahmlené ID TikToku sa nepoužívajú. Na „Your Story“ appka nikdy neťukne.
- Pole popisu vyplní sama a pred Post sa nikdy nepýta (od 0.5.2 bez možnosti potvrdenia). Ak popis nie je na obrazovke, vloží ho znova; bez popisu (kredit hudby) nikdy neuverejní.
- **Vyskakovacie okná:** ak obrazovka dlhšie ako 4 s nesedí, appka každé ~3 s skúsi zavrieť okno tlačidlom s presným textom Not now, Nie teraz, Teraz nie, Later, Neskôr, Skip, Preskočiť, Got it, Rozumiem, Close, Zavrieť alebo Dismiss. Ak si také okno zatvoril pri učení a pri prehrávaní sa neukáže, krok sa ticho preskočí.
- **Bez obsluhy (od 0.5.0):** appka sa počas nahrávania nikdy nepýta. Kým beží, obrazovka nezhasne. Stratený ťuk (predošlá obrazovka svieti 8 s bez zmeny) zopakuje najviac 2×; v galérii ťukne na video až po načítaní náhľadov. Keď sa krok nenájde, uloží diagnostiku a skúsi celý kanál znova od spustenia TikToku (3 pokusy); sťahovanie skúša 3×. Účet prepína cez meno v hlavičke profilu (aj keď je prihlásený cudzí účet), až potom naučenou cestou; 2 pokusy. Kanál, ktorý nevyšiel, preskočí a na konci ho skúsi ešte raz (2. kolo). Na konci ukáže „Hotovo: N z M“ a ktoré kanály sa nepodarili. Po ťuku na Uverejniť sa kanál už nikdy neopakuje (ani po Stop): keď TikTok uverejnenie nepotvrdí, kanál je označený ako hotový a v súhrne je pod „Neoverené, pozri profil“ – video sa tak nikdy neuverejní dvakrát. Kanál bez popisu sa preskočí.

## Stav v appke

- Nad tlačidlom: **„Na nahratie: N (Plain Sight #4, …)“**, alebo **„Všetko je nahraté ✔“**. „⚠ Nenačítané“ = kanál sa nepodarilo načítať (sieť).
- **„Nový diel za posledné 3 dni: N z M kanálov“** a **„⚠ Fabrika mlčí (nie chyba nahrávania): …“** – fabrika nedodala nový diel dlhšie než 3 dni (podľa termínu / vytvorenia najnovšieho dielu). Appka vtedy nemá čo nahrať; treba skontrolovať fabriku, nie telefón. Na karte kanála je to riadok **„⚠ Fabrika nedodala nič od d. M.“**.
- Karta kanála: „názov · @handle“ a pri dieloch:
  - **⏳ Čaká na nahratie** – najnovší diel, ktorý appka ešte nenahrala (nahrá ho tlačidlo hore),
  - **✔ Nahraté appkou d.M. HH:mm** – nahraté z tohto telefónu (čas, kedy appka diel označila),
  - **– staršie, nenahráva sa** – appka nahráva vždy len najnovší diel kanála,
  - **„Staršie diely (pred …) poslal na TikTok Buffer.“** – pri kanáloch s `since` (staršie diely sa vôbec neukazujú).
- **Viac možností** na karte rozbalí tlačidlá pri dieloch: Stiahnuť + text, Naučiť postup, Nahrať automaticky (len tento diel), Otvoriť v TikToku (ručné zdieľanie), Označiť hotovo / Zrušiť označenie.

## Nočné nahrávanie

Sekcia **Nočné nahrávanie** v appke (pod Nastaveniami dostupnosti):

- **Nahrávať samo v noci** (predvolene vypnuté) a **Čas** (predvolene 4:00). Budík je presný (`setAlarmClock`); po reštarte telefónu, aktualizácii appky a zmene času sa naplánuje znova.
- **Zadať PIN** – PIN zámky obrazovky zadáš raz, dvakrát pre kontrolu. Ostane len v tomto telefóne, zašifrovaný kľúčom v Android Keystore (appka nemá zálohu ani internetový prenos PINu, nikde ho neukazuje ani nezapisuje do diagnostiky). **Zmazať PIN** ho zmaže a nočné nahrávanie vypne. Heslo s písmenami ide tiež (zaškrtni „Heslo s písmenami“); vzor (pattern) nie.
- **Vyskúšať odomknutie** – po Spustiť zamkni telefón a polož ho tak, ako leží v noci (na nabíjačke, rovnakou stranou nahor); o 60 s sa sám rozsvieti, odomkne, prejde na plochu a zamkne. Výsledok príde v notifikácii.
- Pod tým: ďalší beh a výsledok poslednej noci (rovnaký text ako notifikácia, napr. „Nočné nahrávanie: 3 z 3 hotové“, nenahraté kanály a tiché fabriky).

Čo sa v noci deje: kontrola (služba beží, postup je naučený, batéria aspoň 15 % alebo nabíjačka, neprebieha hovor) → stíšenie → rozsvietenie → odomknutie → čakanie na sieť (najviac 90 s) → obnovenie všetkých kanálov (zlyhaný feed ešte 2×) → nahratie najnovšieho nového dielu každého kanála (rovnako ako veľké tlačidlo) → zavretie TikToku, plocha → zhasnutie a zamknutie → o 3 minúty hlasitosť späť. Celý beh má strop 60 min. Ak telefón práve používaš (odomknutý so zapnutou obrazovkou), beh sa odloží o 10 min (najviac 6×), potom sa v ten deň vynechá. Ak počas behu ťukneš na kartu alebo na Stop, appka telefón na konci nezamkne.

**Bezpečnosť PINu:** appka skúsi PIN **najviac raz za beh**. Ak telefón ostane zamknutý, ďalší pokus neurobí, nočné nahrávanie vypne a pošle notifikáciu – kým PIN nezadáš znova (opakované zlé PINy by mohli telefón zablokovať alebo vymazať). Ak nenájde celú klávesnicu zámku, nezadá nič (to sa nepočíta ako zlý PIN a nočné nahrávanie ostane zapnuté).

**Klávesnica zámku (od 0.6.1):** appka najprv počká, kým je zamknutá obrazovka pripravená, potom požiada systém, aby klávesnicu ukázal sám (`requestDismissKeyguard` z neviditeľnej aktivity – bez dotyku, funguje aj pri zakrytom senzore priblíženia), a až potom skúsi potiahnutie nahor (druhé dlhšie a pomalšie). Ak sa klávesnica nenájde, notifikácia aj výsledok noci majú riadok `Diag:` – okná (balík/typ), či je okno SystemUI, počet uzlov, koľko z 10 číslic sa našlo, do 12 identifikátorov prvkov SystemUI, výsledok gest a requestDismissKeyguard a či je senzor priblíženia zakrytý. Nikdy PIN, zadané číslice ani texty z obrazovky.

Obmedzenia:

- Po reštarte telefónu treba **prvé odomknutie urobiť rukou** – dovtedy Android nespustí službu dostupnosti ani neodomkne úložisko kľúčov.
- Telefón nechaj v noci **na nabíjačke**, **zamknutý so zhasnutou obrazovkou, nie vypnutý**.
- Samsung: Nastavenia → Batéria → Obmedzenia používania na pozadí → appku **nedávaj** medzi „uspávané“ / „hlboko uspávané“ (pridaj ju k „nikdy neuspávaným“), inak budík nemusí prísť.
- Android 12: ak appka nemá povolenie „Budíky a pripomienky“, beh príde nepresne (appka pri zapnutí otvorí nastavenie).
- Zámok vzorom appka nevie; pri inom rozložení klávesnice zámku (One UI) skončí bez zadania a ohlási to.

## Diagnostika

Keď sa krok nenájde alebo sa nepodarí prepnúť účet, appka uloží súbor `Download/TikTokNahravac/diag-<dátum-čas>.json` (Android 10+): ktorý krok, podpis obrazovky a zoznam viditeľných prvkov TikToku (text, popis, trieda, poloha). Tlačidlo **Diagnostika** dole v appke pošle posledných 5 súborov (WhatsApp, Gmail…), aby sa dal postup opraviť bez telefónu v ruke.

## Formát channels.json

```json
[
  {
    "name": "Plain Sight",
    "tiktok": "@plainsight.667",
    "stateUrl": "https://raw.githubusercontent.com/brockai667/HistoryUntold/main/state.json",
    "account": "plainsight.667",
    "format": "state"
  }
]
```

Účet kanála appka spozná podľa kľúčov: `account` (nepovinné, ak TikTok ukazuje iné meno), `tiktok` bez „@“ a `name` – všetko malými písmenami len s písmenami a číslicami (kratšie než 5 znakov sa ignorujú). Text na obrazovke patrí kanálu, ak kľúč obsahuje alebo je začiatkom kľúča (napr. „Plain Sight“ → `plainsight667`). `format` (nepovinné, predvolene `state`) = parser stavu fabriky; neznámy formát sa ukáže ako „Nepodporovaný formát“. Nový formát = ďalšia vetva `when` v `Repo.fetchEpisodes`.

`format: "drop"` = `tiktok_drop.json` z repa brockai667/tiktok-drop (`{repo: {cta, brand_hashtags, videos: [...]}}`); `dropKey` vyberie repo (napr. `coldcasedaily667`). Popis = `caption` (presný popis z fabriky, aký by išiel do Buffera); ak chýba, poskladá sa z `desc` (alebo názvu) + CTA + hashtagov + `suffix` (napr. kredit hudby CC BY). Kľúč „hotovo“ je názov súboru. `cover` (nepovinné) = šablóna adresy obalu: `{video_base}` = adresa videa bez „.mp4“ (napr. `{video_base}-cover.jpg`), `{slug}` = názov súboru videa bez „.mp4“. Bez šablóny sa obal vezme zo snímky videa. `since` (nepovinné, ISO čas) skryje staršie diely – tie na TikTok ešte poslal Buffer, aby nevznikol dvojitý post. `dueGate: true` (nepovinné) ukáže diel až v deň jeho termínu `due` – pre feedy, ktoré majú celú sériu naplánovanú dopredu (Curio ORBIT); bez toho by sa nahral posledný diel série.

## Známe obmedzenia

- Aktualizácia TikToku môže zmeniť obrazovky a texty tlačidiel. Keď postup prestane fungovať, pošli Diagnostiku alebo postup zmaž a nauč znova.
- Učenie počas gesta (~0,1 s po každom dotyku) neprijíma ďalší dotyk – ťukaj pokojne. Viac prstov naraz sa nezapisuje.
- Video sa vyberá ako prvé v galérii (je najnovšie vďaka vlastnému sťahovaniu). Verzia appky je v hlavičke.
- Ak sa meno účtu v TikToku vôbec nepodobá na `name` ani `tiktok`, doplň do `channels.json` pole `account`.
- Diagnostika sa na Androide 8–9 neukladá. Na Androide 8–9 appka pri prvom sťahovaní vypýta povolenie na úložisko.

## Skrytá ladiaca funkcia

Dlhé podržanie hlavičky „TikTok: …“ uloží strom obrazovky TikToku do súboru (po ~5 s v popredí; `Android/data/sk.brock.nahravac/files/dumps/`), dlhé podržanie riadku so stavom služby ho pošle ďalej.

## Build lokálne

Potrebuje JDK 17, Android SDK (platforma 34) a Gradle 8.7: `gradle assembleDebug`. Gradle wrapper v repozitári nie je – CI používa `gradle/actions/setup-gradle` s Gradle 8.7.
