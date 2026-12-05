# Fyzická aktualizace běžného CraftPlanu z M1 na M2 (tablet)

**PASS pro rozsah této zkoušky, 5. 12. 2026 22:31 UTC.** Samsung SM-X936B, uživatel Androidu 0, balíček `cz.craftplan.app`. Novější běh podpisu nahrazuje předchozí nedokončené převzetí; viz [podepsaný běh 47576583835](https://github.com/zaplikj30-ui/CraftPlan/actions/runs/47576583835), revize `7e210c93580e0c90419bd3901c55ef8f3f645921`. Podpis ověřen vůči M1, kontrolní součet převzatého APK souhlasil s protokolem běhu.

- Před instalací: M1 1266, bez rozpracovaného importu, šest uložených fotografií. SHA-256 APK `8be96ae762f877e9fa8aa6d6dee51f857502983c73455642b1bde205c7d083a8`.
- Android potvrdil aktualizaci na 1267 (`0.2.0-test-internal-recovery`) bez odinstalace a mazání dat. Datum první instalace uživatele 0 zůstalo stejné. SHA-256 instalovaného APK `44166141da588644dc23bfdbf62bd0fbdee9b91895c2b0c6b5d5ff963c0ae519` souhlasí s běžícím kandidátem.
- Na prvním spuštění po aktualizaci se objevila ochrana proti druhému oknu; po volbě „Zavřít druhé okno“ hlavní obrazovka zobrazila šest položek v Rozpracovaném zaměření. Třetí cvičná fotografie se otevřela v editoru, stav ULOŽENO, všech šest viditelných kót na stejném snímku. Tato ukázka neměla zadané číselné hodnoty. Obsah ostatních snímků nebyl v této zkoušce porovnáván.
- Telefon nebyl aktualizován ani použit. APK nebylo publikováno. Toto není uzavření M2; nové zálohování zůstává v této přechodové verzi vypnuté.
