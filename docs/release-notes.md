# DPF Monitor 1.0.6 – tlumené spojnice a pouze nezbytné aktualizace notifikací

## Grafy

- Mezi dvěma platnými měřeními vzdálenými více než 5 minut se vykreslí vodorovný úsek od poslední známé hodnoty až k času dalšího vzorku.
- Spojnice má stejný barevný odstín série, ale sníženou neprůhlednost a přerušovanou čáru. Případná změna hodnoty na začátku následujícího měření se vykreslí svislým tlumeným úsekem, protože okamžik skutečné změny během mezery není znám.
- Jedná se o předpoklad zachování poslední známé hodnoty, nikoli o důkaz, že se ECU senzor během výpadku neměnil. Tato informace je uvedena přímo v aplikaci.
- Mezi běžnými měřeními do 5 minut zůstávají plné jasné čáry. Zachovává se osa 24 hodin, 7 a 30 dnů a skokové grafy pro stav 018B.
- Downsampling pro delší období uchovává vedle prvních/minimálních/maximálních/posledních bodů také oba přesné body ohraničující každou větší mezeru. Zabraňuje tak ztrátě spojujících čar při převzorkování.

## Průběžná notifikace

- Trvalou notifikaci foreground služby Android vyžaduje při prvním spuštění. Opakované volání onStartCommand již nepřepisuje zobrazený text počátečním „Připojuji…“.
- Služba nadále zpracovává telemetrii a ukládá data, ale NotificationManager.notify se volá pouze pokud se viditelný text změnil. Stejný stav a stejný text na každém 4sekundovém cyklu nevyvolá žádnou aktualizaci.
- Změna fáze, dostupnosti ECU, zobrazené hodnoty km nebo další minuty při regeneraci změní výsledný text, a proto se notifikace aktualizuje. Nejde o striktní zákaz dynamických údajů, ale o zákaz redundantních volání pro stejný text.
- setOnlyAlertOnce(true) omezuje opakované rušivé systémové upozornění.
- Samostatná upozornění na události regenerace včetně hlasitého START zůstávají nezávislá. Nejsou potlačena, pokud stejný typ události nastal znovu při jiné jízdě.
- Po skutečném restartu služby je nutné znovu vytvořit její foreground notifikaci; tuto povinnost Androidu obejít nelze.

## Testy a instalace

- JUnit testy kontrolují klasifikaci mezer, uchování jejich krajních bodů, žádnou aktualizaci při identickém textu a aktualizaci při reálné změně obsahu.
- Android CI kontroluje sestavení APK, unit testy, start Androidu 15, přepnutí do grafů, restart a SQLite export.
- Instalovat přes 1.0.5, bez odinstalace, opětovného párování BLE a změn PID algoritmu. Barevnost na fyzickém displeji a oznámení při skutečné regeneraci je nutné otestovat na telefonu.
