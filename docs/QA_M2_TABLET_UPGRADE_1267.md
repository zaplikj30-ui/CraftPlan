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
