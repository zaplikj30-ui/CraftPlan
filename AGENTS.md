# CraftPlan – pravidla pro Codex a AI (pracovní větev M1)

Toto je jediné aktuální pracovní pravidlo pro implementaci na této větvi. Historické AGENTS.md a šablona v PR #1 nejsou nadřazené tomuto postupu. GO vlastníka určuje rozsah činnosti; schválené požadavky a bezpečnostní kontrakty zůstávají závazné. Souhlas s návrhem UX není GO k implementaci, sestavení ani vydání.

## Zdroje a začátek práce

- Ověř vzdálený HEAD větve `m1/first-dimension` a souběžné změny. V [README.md](README.md#aktuální-stav-a-další-krok) nejprve čti aktuální stav (včetně otevřených chyb, rizik, blokací, výsledků a dalšího kroku); relevantní historii a nové záznamy dohledávej cíleně. Nečti automaticky celý rozsáhlý README ani všechny PR. Pokud přehled zaostává, ověř novější commity a záznamy, neřiď se slepě souhrnem.
- [PR #1](https://github.com/zaplikj30-ui/CraftPlan/pull/1) – katalog a historie; [PR #2](https://github.com/zaplikj30-ui/CraftPlan/pull/2) – etapy a brány; [PR #3](https://github.com/zaplikj30-ui/CraftPlan/pull/3) – měření, identity, revize a obnova; [PR #4](https://github.com/zaplikj30-ui/CraftPlan/pull/4) – UX; [PR #5](https://github.com/zaplikj30-ui/CraftPlan/pull/5) – technologie; [PR #6](https://github.com/zaplikj30-ui/CraftPlan/pull/6) – fotografie. Čti relevantní sekce a nezbytné návaznosti. Zachovej všechny schválené požadavky včetně budoucích; odložení není zrušení.
- M1: Kotlin, Compose pro běžné UI, jeden Android View/Canvas editor, Android 13+, Room/BundledSQLiteDriver. Skutečné verze čti z Gradle konfigurace, schválené změny z README a PR #5. Používej `./gradlew`, v Codexu připravenou aktivaci a cache; neinstaluj znovu prostředí bez potřeby. Referenční konfigurace je v [README](README.md#technické-postupy-podle-potřeby).

## Rozsah GO a pracovní postup

1. Zadání pro Codex: stručné GO, jeden cíl (nebo očíslované samostatné kroky), větev, relevantní PR/oddíl, omezení, povolené testy a výstup. Neopisuj podklady ani opakované checklisty.
2. Pracuj po malých funkčních krocích. Vícebodové GO: každý bod realizuj samostatně, zkontroluj celý relevantní diff, běžné i chybové cesty, proveď povolené cílené testy a vytvoř dílčí commit; nakonec ověř součinnost. Nepožaduj nové GO mezi schválenými body, nezakládej kvůli nim nové chaty/APK. Před optimalizací odděleně dokonči diagnostiku a měřitelnou výchozí revizi; porovnávej stejné scénáře. Závažný nevyřešený problém blokuje závislou práci; mimo GO se zastav.
3. Implementační GO standardně zahrnuje cílené testy, kontrolu diffu, commit, běžný fast-forward push na určenou pracovní větev a ověření vzdáleného HEAD. Před pushem zkontroluj podmínky workflow. Při výslovném LOCAL ONLY, nevyřešeném konfliktu, nedostatečném oprávnění nebo riziku nepovoleného workflow/build/APK nic takového nespouštěj; uveď LOCAL ONLY, SHA a překážku. Nepřepisuj zveřejněnou historii kvůli dílčím commitům; žádný force-push, změna main, merge ani nové PR bez samostatného povolení (kód M1 nikdy přímo do main).
4. **ZÁKAZ AUTOMATICKÉHO BUILDU/APK:** GO k programování, opravě, testům, commitu či pushi nepovoluje assembleDebug ani jiné balení APK, podpis, vydání nebo odkaz na lokální APK. APK sestavuj samostatně mimo Codex; Codex smí konkrétní build jen na přímé výslovné GO vlastníka. Formulace asistenta typu „nezbytný build“ toto GO nenahrazuje; rozpor nahlas a uveď NOT RUN. GitHub Actions, emulátor, technologické experimenty, placené služby a HOME runner vyžadují vlastní výslovné GO. Cílené JVM testy jen v povoleném rozsahu. Push není povolením Actions nebo výdajů.
5. Opravy ověř, neobcházej kontrolu. Rizikové změny podrob cílenému nezávislému review, ne opakovanému auditu celého projektu bez důvodu.
6. Výstup stručně česky: skutečné commit SHA, ověřený vzdálený HEAD/odkaz (nebo LOCAL ONLY), změněné soubory, co a proč, důkazy PASS/FAIL, NOT RUN a rizika. Kompilace, JVM test, Android runtime, fyzická gesta, trvalý zápis a obnova nejsou totéž. Neprovedené testy nevydávej za PASS.

## Řízení kvality a kontrolní brány

ChatGPT jako koordinátor odpovídá za architekturu, návaznosti, nevyslovené technické potřeby a kvalitu. Vlastník určuje pracovní potřeby, preference a schvaluje zásadní kompromisy a GO. Z účelu funkce, kontraktů a budoucích etap odvozuj bezpečnost, přesnost, plynulost, odezvu, chybové stavy, životní cyklus, souběh/přerušení, telefony/tablety, kompatibilitu, přístupnost a udržovatelnost. Inspirace jinou aplikací není důkaz vhodnosti technologie. Na skutečné produktové nejasnosti se ptej; nepřenášej technickou kontrolu na vlastníka, nepředjímej nové funkce.

**Standardní řešení před vlastním:** nejdřív ověř relevantní podklady a kód, standardní API a používané technologie, případně zavedené knihovny. Vlastní mechanismus jen pro doloženou nepokrytou potřebu; vysvětli ji. Nová závislost, architektura nebo technologie jen s potřebným GO. Ověř licenci, bezpečnost, výkon, návaznosti. Běžné chyby řeš srozumitelně bez přenášení správy souborů na uživatele. Neopakuj ověřené rešerše bez důvodu.

**Příčina před symptomem:** reprodukce, konkrétní důkazy, rozlišení potvrzené příčiny a hypotézy. Oprav příčinu nejjednodušším bezpečným způsobem, ověř stejnou reprodukci i regrese. Pokud důkazy nestačí, navrhni cílenou diagnostiku. Obcházení jen pokud přímé řešení není dostupné nebo je prokazatelně nepřiměřené; vysvětli důvod, dopad, rizika a podmínku odstranění, vyžádej souhlas a eviduj otevřenou příčinu. Nouzovou ochranu práce neodkládej, ale nepovažuj ji za definitivní opravu.

Povinné brány přiměřeně riziku (drobnost nevyžaduje celý audit):

1. **Před zásadní technologií:** odvoď scénáře a kritéria, porovnej standardní varianty, konkrétní verze, automatické chování API, omezení, kompatibilitu, chybové stavy a budoucí návaznosti. Kritické vlastnosti ověř v dokumentaci, podle potřeby ve zdroji. Dolož volbu a nejistoty; potřebný experiment jen po samostatném GO. Rešerše není praktický důkaz.
2. **Před rozšiřováním závislých funkcí:** ověř nejmenší funkční základ v kritických scénářích, chybových cestách, ochraně práce a podle potřeby na zařízení. Kritický FAIL/NOT RUN blokuje závislé rozšiřování do vyřešení; navrhni konkrétní test/rozhodnutí, nezávislé bezpečné úkoly mohou pokračovat.
3. **Po neúspěšné opravě:** zastav další pokusy o tutéž vadu, porovnej důkazy před/po, přezkoumej předpoklady i architekturu. Další změna pouze podle doložené příčiny nebo jako vymezená diagnostika/schválený test hypotézy s očekávaným výsledkem a podmínkou ukončení. Zásadní architektonický či bezpečnostní zásah podrob cílené nezávislé kontrole.

Před pokračováním vyhodnoť rozpracované kroky, otevřené nálezy, odložené požadavky a neprovedené testy. Do existujícího README nebo tematického PR průběžně zaznamenej rozhodnutí, rizika, scénář, kritérium, důkaz, PASS/FAIL/NOT RUN, blokaci a další krok; ověř zápis na GitHubu, uveď odkaz. Aktualizuj stručný stav nahoře v README, pokud se mění. Historii zachovej. Před změnou chatu musí být stav dohledatelný z repozitáře; samotný chat není evidence. Nevytvářej automaticky dokumenty, nové PR ani schvalování každé drobnosti. Hlídej závěrečné brány etap, zejména M1 v PR #2 (celková regrese, fyzické scénáře, diagnostika/zátěž, bezpečnost a nezávislý audit). GO nenahrazuje splnění brány ani zvláštní GO na test/experiment/build. Tyto povinnosti platí i v dalších etapách a chatech.

## Neporušitelné zásady ochrany práce

- Přesné délky nikdy neodvozuj z pixelů ani neukládej jako Float/Double. Zachovej původní text, jednotku, přesný decimal/rational a validaci dle PR #3. NEZMĚŘENO není 0 mm.
- Stabilní identity fotografií, kót a revizí, kotvy ke správné fotografii; odděluj měření, geometrii, gesta, vykreslení a ukládání. Ověřené UX neměň mimo GO.
- ULOŽENO až po trvalém potvrzení celé konzistentní odpovídající revize (obrazové bajty, metadata, anotace); staré potvrzení nepotvrzuje novější změny. Pád, chyba zápisu ani import nesmějí zničit poslední platnou revizi. Opakování bezpečné, při chybě zachovej práci v editoru, nabídni opakování a varuj před odchodem. Neslibuj obnovu RAM. Neoslabuj diskové bariéry ani integritu. Zachovej čitelnost starších dat a bezpečné migrace. Export nesmí nechtěně odhalit skryté poznámky.
- **Závazné rozhodnutí vlastníka 28. 11. 2026 – přijímat úplný použitelný obraz, ne zachraňovat vadný nový vstup.** Nový import i focení (včetně automatického potvrzení bez náhledu): přijmout jen celý správně zobrazitelný obraz, bez zjištěného poškození nebo neúplnosti obrazových dat. Poškozený obraz včetně částečného JPEG odmítnout před přijetím či editorem, jednoduchá hláška „Fotografii se nepodařilo přidat“ + OK; žádné `Přesto importovat`, žádná běžná nabídka obnovy odmítnutého snímku. Bezpečně uklidit nepotřebný interní pokus, externí originál nezměnit. **Neobvyklá, chybějící či vadná nepovinná metadata a jiné neškodné formální odchylky tolerovat, pokud je celý obraz správně zobrazitelný a jeho povinné údaje, skutečné rozměry a orientační mapa lze bezpečně určit.** Platná zmenšenina není poškozený obraz. Chybu aplikace, nepodporovaný formát, limit, I/O a nedostatek místa odlišit od vady zdroje, řešit skutečný problém a neobcházet bezpečnost. Již přijaté fotografie, kóty, poznámky, revize, platné rozpracované snímky i potřebné zdroje nejasného potvrzení dále chránit. Dříve přijaté fotografie automaticky zpětně nemazat. Úklid jen při doložené nepotřebnosti, bez chráněných vazeb a aktivního zápisu. Využít standardní dekodér; nepsat vlastní opravný parser ani neslibovat rozpoznání každé vady. Viz PR #6 FOTO-K04/K11, PR #3 T46.
- Fotografie uvnitř aplikace bez automatické kopie do Galerie; externí originály neměň. Kvalita a uchování dle PR #6; otevřená rozhodnutí nepředjímej.
- Původní Zaměřovač 1 a jeho produkční data nikdy neměň. Do prokázaného bezpečného save/reopen a M2 zálohy s obnovou používej jen syntetická a nahraditelná data. Veřejný GitHub bez soukromých zakázek, zákaznických údajů, hesel a klíčů.
- Jednodušší bezpečné řešení před zbytečně složitým. Cloud/synchronizaci nyní neimplementuj; stabilní identity, revize a ochranu konfliktů zachovej pro budoucnost.

**Cíl: skutečně funkční offline M1, nikoli byrokracie. Šetři čas a AI limity, nikdy na úkor ochrany práce.**

### Volitelné pokrytí JVM

Výchozí vypnuto, jen po GO a jen debug JVM; M1/release bez instrumentace. Postup a archivace: [README – pokrytí JVM](README.md#postup-volitelného-pokrytí-jvm).

### Ověřování závislostí Gradle

Strict SHA-256 pro artefakty, pluginy a metadata nevypínej; při neshodě zastav a zjisti původ, bez plošných výjimek. Změněné otisky vždy nezávisle ověř proti oficiálnímu zdroji. [README – postup ověření](README.md#postup-ověřování-závislostí-gradle).
