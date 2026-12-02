# DPF Monitor 1.0.4 – korektní vyhodnocení konce regenerace a úplná diagnostika

## Oprava vyhodnocení regenerace

Na cestě 2026-12-02 nastal reset DID \`222089\` v čase 08:52:50 UTC **mezi prvním a druhým rámcem 018B PASSIVE**; reset DID \`22208D\` přišel v 08:53:09 UTC. Starý algoritmus při vstupu do COOL_DOWN přepsal předchozí hodnotu čítače již resetovanou nulou, a v 08:54:22 UTC proto chybně ohlásil pravděpodobné přerušení. Data ECU jednoznačně dokládají dokončení.

- Stavový automat používá perzistentní důkazní údaje pro každou regeneraci. Hodnoty před resetem a potvrzené resety se **latchují již ve fázi ACTIVE**, nikoliv až po přechodu na PASSIVE.
- Nový stav **FINISH_PENDING** po skončení aktivní fáze. Samotné vypršení časového limitu bez důkazu resetů nastaví **UNRESOLVED**, nikoliv INTERRUPTED.
- Úspěšné dokončení je doloženo nezávislými resetovanými \`22208D\` i \`222089\` a skončením aktivní indikace; oba resety mohou přijít v libovolném pořadí nebo při pozdější jízdě.
- Při krátkém BLE reconnectu se nespouští upozornění na „novou jízdu“. Nová jízda vyžaduje validní RPM z \`010C\` a od posledního výpadku alespoň 15 minut; před rozhodnutím se počká na aktuální ECU čítače.
- Pravděpodobné přerušení lze oznámit až po potvrzené další jízdě s nenulovanými čítači, vysokými sazemi a neaktivním \`018B\`.
- Pokud historická událost INTERRUPT z v1.0.3 odporuje uložené telemetrii (v intervalu 30 minut před událostí jsou prokazatelné obě resetovací sekvence a aktivní 018B), přidá se jednorázová opravná událost **CORRECTED_COMPLETE**. Původní událost zůstává kvůli auditu, nejnovější stav se opraví.

## Diagnostika – communication.txt

Uživatel poskytl export v1.0.3 s 45 199 řádky telemetry.csv, ale **communication.txt měl nulovou délku**.

- Každá nová diagnostická odpověď ECU se ukládá atomicky do \`samples\` i \`communications\` v jedné databázové transakci, včetně chybových odpovědí.
- Export communication.txt zahrnuje jak záznamy provozního/ELM/BLE loggeru, tak **zrekonstruované TX/RX** ze všech původních řádků \`samples\` (proto nejsou ztracena ani starší měření, která neměla přímý textový log). Některé řádky se mohou překrývat, což je v souboru výslovně označeno.
- Stávající soukromá SQLite databáze a 30denní retence zůstávají zachovány, bez migrace schématu. Export ZIP se streamuje přímo do vybraného úložiště.
- Android instrumentační test přímo ověřuje, že communication.txt není prázdný **ani při prázdné tabulce communications**, a testuje atomický zápis do obou tabulek i retrospektivní opravu falešné události.

## Zachováno

BLE automatické připojování v1.0.3, VIN, notifikace spuštění, dashboard, grafy a podpis APK. Aktualizaci provést přes existující 1.0.3 bez odinstalace.

Poznámka: Android emulator ověřuje aplikaci a lokální databázi, nikoliv skutečný VAG/ELM hardware. Diagnostické ZIP soubory mohou obsahovat VIN – do veřejného repozitáře se nepřidávají.
