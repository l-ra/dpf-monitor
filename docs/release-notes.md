# DPF Monitor 1.0.8

- BLE advertising na pozadí: ALL_MATCHES, bez závislosti na jednorázovém FIRST_MATCH. Deduplikace podle adresy, 10 s; během aktivního GATT spojení se oznámení nezpracovávají.
- Přímý GATT pokus na známé MAC po čerstvém advertisingu/CDM; jiná adresa stále vyžaduje sken a ověření VIN. Záznam zdroje, RSSI, času detekce a latence.
- Registrace skeneru je idempotentní, kontrolována při záložních pokusech a obnovována po 30 minutách nebo chybě; ochrana proti častým registracím. Asynchronní chyby jsou zaznamenány.
- Záložní interval nejvýše 120 s mezi pokusy (plus sken a GATT; Android může během spánku prodloužit čekání). Watchdog používá uptimeMillis, aby nezaměňoval hluboký spánek se zaseknutím.
- Dashboard při výpadku ponechává poslední uložené hodnoty, včetně odhadů a čítačů, bez jejich dalšího přepočítávání. Oranžové hodnoty a výrazný nápis NEJDE O ŽIVÁ DATA s datem a stářím posledního měření. Aktuální stav regenerace je neznámý. Uložený snímek je vázán na VIN a přežije restart služby i telefonu. Po obnovení měření se vrátí běžné barvy. Starší verze nemusí mít již ztracené hodnoty dostupné do prvního nového měření.
- Zachováno ověřování VIN a 30denní historie. Bez automatického rušení párování.
- Jednotkové testy záložního plánu. Chování skutečného BLE adaptéru a režimu spánku Androidu je potřeba ověřit na telefonu.
