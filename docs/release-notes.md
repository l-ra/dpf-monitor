# DPF Monitor 1.0.5 – přehledné grafy a oprava historického stavu

## Analýza exportu 1.0.4 z 2. prosince 2026

- Export obsahoval **2 837 telemetrických záznamů** od 09:30:18 do 10:52:47 UTC a pouze **2 události ECU**. Starší regenerace ani historické INTERRUPT / CORRECTED_COMPLETE v lokálních záznamech nebyly. Příčinu absence starších dat nelze z exportu samotného určit.
- V dostupném intervalu bylo **1 559 platných neaktivních 018B** (a 78 chybných/neúplně dekódovaných); nebyla zachycena aktivní regenerace.
- DID 22207D zůstával na nule; to je správné, protože v dostupném časovém intervalu neproběhla aktivní regenerace.
- 22208D rostl z **17,8 na 32,9 km**, 222089 z **2 205 na 4 578 s** a 22208B z **6,83 na 8,26 g**. Teploty se měnily. DID 22208C byl kolem -9,99 g a jeho převod/interpretace zatím není ověřená.
- Soubor **communication.txt nyní funguje** a měl přibližně 694 kB; změny v 1.0.4 tento problém vyřešily.

## Opravy grafů

- Výběr **24 hodin / 7 dní / 30 dní** nyní skutečně určuje pevný začátek i konec horizontální osy. Graf se neroztáhne přes celé období jen proto, že v databázi existuje 80 minut měření.
- Všechny grafy sdílejí shodné časové meze. Osa X zobrazuje správné datum/čas v lokálním časovém pásmu telefonu a nemění jen křivky při zachování popisek 24 hodin.
- Data se už **neprůměrují přes několikahodinové SQL koše**, protože tak mohly zaniknout krátké aktivní regenerace a resety čítačů. Redukce na přiměřený počet bodů uchovává první a poslední hodnotu i minima/maxima každého časového úseku.
- Mezi samostatnými jízdami a výpadky spojení (více než 5 minut) se již nekreslí spojnice.
- Nový graf **Aktivní regenerace (0/1)** přímo z ECU indikace 018B; samostatný graf **Čas od poslední regenerace (222089)**.
- Vypočtené saze 22208B a sporný druhý údaj 22208C jsou v **oddělených grafech**, aby záporná hodnota -10 g uměle nezploštila kladné hodnoty.
- Nad grafy se uvádí skutečný dostupný interval měření a počet záznamů. Absence starších dat se nezakrývá falešnou křivkou.

## Historické upozornění a průběh DPF

- Aktuální stav DPF na hlavním dashboardu je oddělen od historického výsledku: jestliže ECU **nyní** vrací 018B INACTIVE, hlavní stav říká „Regenerace neprobíhá“, nikoli „Možné přerušení“ jako by k němu docházelo právě teď.
- Historický neověřený/pravděpodobně přerušený cyklus se uvádí zvlášť jako historická informace. **Bez starých vzorků v DB nelze zpětně prohlásit dokončení.**
- Auditní korekce CORRECTED_COMPLETE se při dalším spuštění znovu načte a trvale promítne, i když původní korekce vznikla už ve 1.0.4.
- Retrospektivní přehodnocení se spouští i z Activity **bez napájeného BLE adaptéru**; v SQLite musí být obě potvrzená vysoká→nízká počítadla a aktivní 018B (nebo již dříve potvrzená korekce).
- Na detailní obrazovce jsou **historie regenerací a diagnostika BLE/ECU oddělené**. Série chyb spojení tak nevytlačí události dokončení a spuštění z viditelného seznamu.

## Testy

- Čisté JUnit testy kontrolují pevné meze všech rozsahů, uchování krátkého průběhu regenerace a nuly resetovaných čítačů.
- Android instrumentační testy ověřují SQLite query pro 1/7/30denní rozsah, hodnoty stavu 018B 0/1, zachování historické korekce, oddělené seznamy událostí a dosavadní CSV/ZIP export.
- Android 15 emulátor kontroluje start aplikace, obrazovky a lokální databázi. Zkouška s fyzickým ELM327 a dalším cyklem regenerace je stále nezbytná.

## Aktualizace a omezení

Instalovat přímo přes 1.0.4, **bez odinstalace a bez vymazání dat**. BLE reconnect, VIN vazba, 30denní retence a oznámení začátku regenerace zůstávají beze změny. Tato verze neumí sama obnovit stará měření, která nejsou ani v databázi, ani v přiloženém ZIPu. Předchozí exporty je vhodné bezpečně uschovat; obsahují VIN a časy jízd.
