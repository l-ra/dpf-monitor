# DPF Monitor 1.0.7 – obnova BLE po dlouhé nedostupnosti

- Aktivní vyhledávání po 5 s, 15 s, 60 s, 5 min nebo 15 min podle doby bez monitoringu (hranice 2 min, 10 min, 1 h a 6 h). Doba skenu a připojení je navíc; signál přítomnosti z Androidu a ruční připojení mohou čekání zkrátit.
- Ruční připojení obnoví registraci skenování a pozorování CDM; opakované chyby spouštějí omezenou obnovu registrací (nejvýše jednou za 5 minut). GATT relaci uzavírá její pracovní vlákno, opožděné callbacky jsou ignorovány.
- Watchdog běžící služby hlídá překročení časového limitu pracovní smyčky a požádá o kooperativní připojení znovu. Nenahrazuje OS při násilném ukončení procesu.
- Oddělení BLE, inicializace ELM a spící ECU: po úspěšné inicializaci ELM se nedostupná ECU zkouší každých 30 s přes zachované GATT spojení; VIN se ověří před monitoringem.
- Logování adresy BLE, RSSI, bondState, stavu GATT, důvodu obnovy a odložených pokusů.
- Nastavení: Obnovit BLE asociaci (zachovat VIN). Výběr adaptéru vyžaduje souhlas uživatele; vozidlo se stále ověřuje podle VIN. Bez resetu historie.
- Neprovádí automatické vypnutí systémového Bluetooth ani rušení kryptografického bondingu. Android ani adaptér nelze plně otestovat bez fyzického zařízení.
- Testy pokrývají hranice adaptivního plánu. Instalovat přes předchozí verzi.
