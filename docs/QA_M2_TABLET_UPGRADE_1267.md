# Fyzická aktualizace běžného CraftPlanu z M1 na M2 (tablet)

**PASS pro rozsah této zkoušky, 5. 12. 2026 22:31 UTC.** Samsung SM-X936B, uživatel Androidu 0, balíček `cz.craftplan.app`. Novější běh podpisu nahrazuje předchozí nedokončené převzetí; viz [podepsaný běh 47576583835](https://github.com/zaplikj30-ui/CraftPlan/actions/runs/47576583835), revize `7e210c93580e0c90419bd3901c55ef8f3f645921`. Podpis ověřen vůči M1, kontrolní součet převzatého APK souhlasil s protokolem běhu.

- Před instalací: M1 1266, bez rozpracovaného importu, šest uložených fotografií. SHA-256 APK `8be96ae762f877e9fa8aa6d6dee51f857502983c73455642b1bde205c7d083a8`.
- Android potvrdil aktualizaci na 1267 (`0.2.0-test-internal-recovery`) bez odinstalace a mazání dat. Datum první instalace uživatele 0 zůstalo stejné. SHA-256 instalovaného APK `44166141da588644dc23bfdbf62bd0fbdee9b91895c2b0c6b5d5ff963c0ae519` souhlasí s běžícím kandidátem.
- Na prvním spuštění po aktualizaci se objevila ochrana proti druhému oknu; po volbě „Zavřít druhé okno“ hlavní obrazovka zobrazila šest položek v Rozpracovaném zaměření. Třetí cvičná fotografie se otevřela v editoru, stav ULOŽENO, všech šest viditelných kót na stejném snímku. Tato ukázka neměla zadané číselné hodnoty. Obsah ostatních snímků nebyl v této zkoušce porovnáván.
- Telefon nebyl aktualizován ani použit. APK nebylo publikováno. Toto není uzavření M2; nové zálohování zůstává v této přechodové verzi vypnuté.

## Přerušení přímé obnovy a zobrazení výsledku po restartu

**PASS 2/2 na stejném fyzickém SM-X936B, 5. 12. 2026.** Oddělený `cz.craftplan.app.m2standardqa` s vlastním syntetickým pracovním adresářem pro každou fázi. Otisky instalovaných APK aplikace `9bcdf92bb134e560a1334f246e5131522fa9be5f12700ba154db21d94d7e6ba6` a runneru `9b5c0c927fa1a984d7cf3ff74103bbe95c88bcaf5d7035de0f2d1186ff6cdd19`; obě APK již na tabletu.
- `StorageRuntimeQaTest#killStandardDirectRestoreWithReceipt`: řízené ukončení procesu před potvrzením transakce a po potvrzení před odpovědí; očekávaný výstup obou producentů `Process crashed`.
- `StorageRuntimeQaTest#verifyStandardDirectRestoreDialogAfterKill`: oba ověřovací běhy v novém procesu `OK (1 test)`, `INSTRUMENTATION_CODE: -1`, 2,035 s / 1,840 s. Před potvrzením se neúplný zápis nepoužil, zobrazil se nedokončený výsledek a obnova šla zopakovat. Po potvrzení aplikace zobrazila dokončený výsledek; uchovala jednu revizi a přesné obrazové bajty bez duplikátu. Zdrojový ZIP a vedlejší kontrolní soubor zůstaly nezměněné.
- Parametry: `craftplanStandardTabletQa=true`, `craftplanDirectRestoreRestartQa=true`, `craftplanStandardRestartPhase=before|after`, jedinečný `craftplanStandardRestartNonce` pro každou dvojici běhů. Poznámka k automatizaci: standardní výstup runneru nepřenesl pomocný `println`; JUnit a návratový kód jsou důkaz úspěchu ověřovače.
- Běžný CraftPlan má stále shodný otisk 1267, zálohování se v něm nezapínalo. Ověřena přímá čistá obnova v odděleném sestavení, nikoli výpadek napájení ani nová aktivace v běžném APK. Telefon mimo rozsah.

## Aktivace zálohování v původním CraftPlanu, tablet 1267 → 1268

**PASS 5. 12. 2026 přibližně 22:48–22:51 UTC, SM-X936B, Android uživatel 0.** [Podpis a kontrola sestavení 47578395002](https://github.com/zaplikj30-ui/CraftPlan/actions/runs/47578395002), revize `a0a9e3d266adb730510a3f1303542f88c55f3569`. Podepsaná verze `1268 / 0.2.0-test-internal-backup` aktualizovala `cz.craftplan.app` na místě bez odinstalace a mazání. Zůstal stejný datum a čas původní instalace; SHA-256 nainstalovaného APK `7249a4a0e086db5bffa48869222a43a065e96a1054e55113344be180ab83c0eb` souhlasí s výsledkem podpisu a převzetí.
- **PASS skutečné Nastavení → Zálohování a obnova → Vytvořit zálohu → Uložit ZIP.** Nový lokální zkušební soubor ve Stažených souborech má 4 393 640 B a SHA-256 `6df622cdd9e9f4f074d1b3d3caca93f0311437fea432bac5afbd6a387557ee05`. CraftPlan potvrdil „ZIP uložen a ověřen znovu přečtením“ a přehled „4,39 MB · Počet fotek: 6“, včetně Koše. Testovací ZIP zůstal na tabletu.
- **PASS přímá obnova odmítnuta v obsazeném prostoru.** Vybrán stejný lokální ZIP systémovým dialogem a potvrzena obnova. Aplikace zobrazila „Aplikace už obsahuje práci. Nic se nepřepsalo.“ Po návratu v Rozpracovaném zaměření stále přesně šest fotek, shodný otisk ZIP. Čistou obnovu v tomto běžném APK jsme nespouštěli, aby zkouška nevyžadovala mazání; obnovu a přerušení dokládá předchozí izolované ověření.
- Telefon beze změny. Tato zkušební aktualizace neaktivuje import kopie do obsazeného prostoru, sdílení ani operace Koše celých zakázek. Nejde o veřejné vydání ani o uzavření M2.

### Doplňková zkouška importu přesně stejného ZIPu

**PASS v oddělené `cz.craftplan.app.m2standardroundqa`, SM-X936B.** Vytvořený ZIP běžné verze 1268 (SHA výše) byl nalezen podle přesného názvu v systémovém výběru. Náhled uvedl 6 fotek, 43 revizí a žádné organizační položky ze zdroje. Po výslovném potvrzení se v testovací aplikaci, která již měla jednu vlastní fotku, objevilo 7 fotek. Po novém procesu zůstalo 7 fotek. SHA zdrojového ZIPu zůstal shodný. Ověřen je počet a výsledek importu, nikoli nová byte-for-byte kontrola všech 43 revizí; organizační vazby z tohoto ZIPu nelze vyvozovat. Starší oddělená `m2qa` s prázdným seznamem odmítla čistou obnovu jako obsazený prostor. Její data nebyla smazána, pro čistou zkoušku je potřeba nová prázdná identita.

### Čistá obnova skutečné zálohy 1268 a přesné porovnání

**PASS na fyzickém SM-X936B (5. 12. 2026 přibližně 22:59–23:00 UTC).** Oddělená nová instalace `cz.craftplan.app.m2clean1269qa` s prázdným prostorem. Pouze dočasná změna názvu balíčku standardní QA na dvou místech (Gradle + runtime), žádná změna skladby dat; offline strict `:app:assembleDebug` prošlo, APK SHA-256 `21152201de6276a5b1df34cbf9cd4138f54c71341dbd8786ed3d32fdc145650c`.
- Skutečné Nastavení → Zálohování a obnova → výběr stejného ZIPu v Androidu → Obnovit zobrazilo „Záloha byla obnovena.“ Po potvrzení dokladu jsme v nové instalaci vytvořili nový ověřený ZIP se 6 fotkami.
- Souhlasí všech 6 názvů/ID médií a jejich SHA-256; shodný je také celý binární manifest po vynechání dvou podle návrhu nových UUID archivu a snímku. Tím souhlasí i bajty všech 43 revizí, kót a jejich vazeb v tomto vzorku. Normalizovaný obsah manifestu SHA-256 `5a1381459fabbb31326d2db2cca4d288b0d09f64750108fa4fb4fbd6b7adef45`. Zkouška nezahrnovala zakázky nebo složky ve zdrojovém ZIPu, podrobnější křížový test zakázek je v mapě závazků.
- Původní aplikace se nemazala a telefon se nepoužil. Běžný kandidát s importem kopie a vratným Košem má oddělené zapojení ve zdroji [b3c0a7b](https://github.com/zaplikj30-ui/CraftPlan/commit/b3c0a7b6732c119bfe6f1c257c84b262ee5e53ad), dosud nepodepsán a neinstalován.

### Cílené JVM kontroly kandidáta 1269

**PASS 99/99 (14 sad, 0 chyb, 0 selhání, 0 přeskočených).** Přísný offline běh `:app:testDebugUnitTest` nad aplikačním kódem kandidáta [b3c0a7b](https://github.com/zaplikj30-ui/CraftPlan/commit/b3c0a7b6732c119bfe6f1c257c84b262ee5e53ad), filtry `*PortableBackup*Test`, `*VerifiedBackupSummaryTest`, `*BackupWorkspaceWindowAdmissionTest`. Sečteno z JUnit XML jednotlivých sad. Samostatný nepodepsaný nedebugový build 1269 s oběma aktivačními volbami a lintVital také PASS, SHA-256 `3dc57871bbcc0a2371a8f245a96945765a51653a95a6e6390b2101bcfb52373e`. Unit testy ani nepodepsaný build nenahrazují instalaci a kontrolu na tabletu.

## Integrované interní M2 1269 na fyzickém tabletu

**PASS v rozsahu tabletové přejímky, 5.–6. 12. 2026.** [Podpis 47580243107](https://github.com/zaplikj30-ui/CraftPlan/actions/runs/47580243107), zdroj `2dd2600b7d4a30e3ad38c663063da46b6a9c31f1`. Zpětně porovnány otisky převzatého a nainstalovaného APK `c1e9819cb552ec3e385a06bab766b7bfbdb4091fc4e7e14e2872405170bb1628`. Původní `cz.craftplan.app` na SM-X936B aktualizován z 1268 na `1269 / 0.2.0-test-internal-m2` bez odinstalace a vymazání dat. Datum první instalace v uživateli 0 zůstalo stejné; šest zkušebních fotek zůstalo v přehledu.
- **Import jako kopie:** skutečný systémový výběr stejného ověřeného cvičného ZIP zobrazil přesně 6 fotek, 43 revizí, 0 nových organizačních položek. Náhled byl zrušen bez zápisu; šest původních fotek zůstalo. Dokončený zápis stejného archivu a jeho restart už prošel odděleně výše.
- **Vratný Koš zakázek:** vytvořen čistě zkušební zákazník TEST-M2-1269 a prázdná zakázka TEST-KOS-1269, přesunuta do Koše, po návratu obnovena zpět pod stejného zákazníka a otevřena. Žádný trvalý výmaz a šest ostatních fotek zůstalo. Zkušební položky jsou v aplikaci záměrně ponechané.
- **Sdílení ZIP:** vytvořena zkušební záloha, otevřena skutečná systémová nabídka Androidu a zrušena bez výběru příjemce. Přenos do konkrétní služby ani sdílení velkého archivu v této verzi netestováno.
- Pouze tablet, telefon a veřejné vydání mimo rozsah. Zkouška nezavírá nepokryté prohlížení bez nechtěných úprav, scénáře chybějících médií/plného disku ve finálním toku a další skutečně otevřené položky plánu.


## Běžný CraftPlan 1270 na fyzickém tabletu

**PASS, 6. 12. 2026, pouze SM-X936B, profil 0.** [Jediný schválený podpis 47582613579](https://github.com/zaplikj30-ui/CraftPlan/actions/runs/47582613579), zdroj `768051bfb8e9d070e704de075b627d8024f81eb5`. Strict sestavení, lintVital, kontrola podpisu a identity proti M1 1266 a výslovná kontrola verze 1270 prošly. Přenesl se jediný šifrovaný artefakt, SHA-256 archivu `dcebeca665fb0e3e8edf82ad772eea1d6c363db37251f2661db2c56704355f1f`. APK po rozšifrování a přímo v tabletu mělo shodný SHA-256 `3faddec2109175bdb8d3b0a24b2171d52350bfab66a3c050527fa353717686a0`.
- Aktualizace původní aplikace `cz.craftplan.app` z 1269 na 1270 bez odinstalace a mazání dat. Datum první instalace `2026-12-04 13:49:32` zůstalo stejné.
- V přehledu před i po aktualizaci šest původních zkušebních fotek. Podržení jedné fotky a ⋮ → **Prohlédnout fotografii** načetlo náhled bez úprav; krátké klepnutí otevřelo editor se stavem **ULOŽENO**. Po návratu bylo stále všech šest položek. Výstup `TABLET_1270_PREVIEW_AND_EDITOR_VERIFIED_PHOTOS_6_BEFORE_AFTER`.
- Zkoušky chyb včetně dočasně chybějícího vlastního média a simulovaného nedostatku místa proběhly předem v oddělené testovací aplikaci, [ověření 5/5](https://github.com/zaplikj30-ui/CraftPlan/commit/2e1e2c6eb85e68ce6195aff5b7b4c2ddee0e7359). V běžném APK se tyto chyby záměrně nevyvolávaly. Telefon, veřejné vydání a změny hlavní větve nebyly provedeny.


## Běžný CraftPlan 1270 na fyzickém telefonu

**PASS, 6. 12. 2026, Samsung Galaxy S24 Ultra (SM-S928B), profil 0.** Běžná instalace byla přímo aktualizována z původního podepsaného M1 1266 na interní M2 1270. Použilo se přesně stejné APK jako na tabletu, bez nového sestavení a podpisu. Nainstalovaný SHA-256 byl 3faddec2109175bdb8d3b0a24b2171d52350bfab66a3c050527fa353717686a0. Původní datum první instalace zůstalo stejné; žádná odinstalace ani vymazání dat.

Po aktualizaci bylo v přehledu vidět 13 uložených fotografií. Před aktualizací se na úvodní obrazovce M1 soupis fotek neověřoval, takže nejde o srovnání kompletních počtů před a po. Podržení první fotky a volba Prohlédnout fotografii otevřely náhled bez úprav; krátké klepnutí otevřelo tutéž fotku v editoru se stavem ULOŽENO. Po zkoušce návrat do přehledu. Výstup PHONE_PREVIEW_EDITOR_PASS. Na telefonu se nevyvolávala chyba úložiště, znovu se netestovala 90GB záloha a neprovádělo veřejné vydání.

## Běžný CraftPlan 1271: ovládání a přesun na tabletu i telefonu

**PASS, 6. 12. 2026.** [Jediný schválený podpisový běh 47586749667](https://github.com/zaplikj30-ui/CraftPlan/actions/runs/47586749667), zdroj `7827535b7d8794b5dd461f6e7ec65b3b4833d4ac`, aplikační změny do `3591ed2158e5841ee1d43abfb17ce15dc7368272`. Strict sestavení, lintVital, kontrola kompatibilního podpisu proti M1 1266 a ověření identity balíčku `cz.craftplan.app` prošly. Přenesl se pouze šifrovaný artefakt, SHA-256 `c955e6912b6a2b610ce72eb3d70882c76a88c318505a44a0fcb05ed7950a1fc8`. Stejné APK po ověření a na obou zařízeních mělo SHA-256 `54aa1384e7eb2af4c966a9d0ebe9e65858b2a8c9b354559a9a7a9d5a99564ae5`.

- Obě instalace byly aktualizací původní 1270 v profilu 0, bez odinstalace a mazání dat. Původní datum první instalace zůstalo stejné (SM-X936B a SM-S928B).
- Na obou fyzických zařízeních: spodní Přidat, viditelné akce focení, série, importu a zakázky; nastavení fotoaparátu a obou kvalit z vysunutého panelu i z hlavního menu; návrat ze stejného nastavení zpět do místa vstupu. Ověření ovládání, nikoli nová zkouška fotografování nebo kvality snímků.
- Na obou fyzických zařízeních: vytvořit označeného cvičného zákazníka a zakázku, vybrat a importovat přesně označený cvičný JPEG, ověřit ULOŽENO, zkopírovat do Nezařazených u zákazníka a ověřit doklad jedné kopie i zachování originálu v zakázce, stejný originál přesunout, ověřit prázdnou zakázku, dva snímky v Nezařazených a znovu otevřít editor se stavem ULOŽENO. Vnější cvičný soubor uklizen; v aplikaci zůstaly označené cvičné položky. Markery `SYNTHETIC_PHOTO_IMPORT_COPY_MOVE_REOPEN_VERIFIED_Tablet` a `SYNTHETIC_PHOTO_IMPORT_COPY_MOVE_REOPEN_VERIFIED_Telefon`.
- **NOT RUN:** držení a tah více fotek v této podepsané sestavě, otočení a rozdělená obrazovka, nový test snímání nebo obnovy zálohy. Samostatný Kontakt zákazníka není součástí 1271. Žádné veřejné vydání.
