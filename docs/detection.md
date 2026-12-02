# Detekce regenerace na základě zachycené jízdy

## Přímé signály a časová osa

Záznam 2026-11-21 11:52:57–12:50:36 UTC:
- První 018B s bajty 53 03 FF 00: 12:24:01.618 UTC.
- Poslední aktivní 53 03 FF 00: 12:41:15.730 UTC.
- První pasivní 53 01 00 00: 12:41:17.316 UTC.
- Následně 53 00 00 00. Aktivní fáze cca 17 min 16 s.
- DID 220809 mění 0000 -> 0287 -> 0000.
- DID 22207D během aktivní regenerace roste a po ní se resetuje. Naměřená regrese: 1,56236 jednotky/s, tj. 0,64006 sekundy na jednotku.
- DID 22208D klesne po regeneraci z 187,3 km na 0,1 km.
- DID 222089 po ní klesne z 0BB5 na 0002. Přírůstek cca 0,14194 jednotky/s = 7,045 sekundy na jednotku.
- Vypočtená hmotnost sazí přibližně 24,0 g u spuštění, cca 5,7 g po dokončení.
- Maximální teplota A podle použitého přepočtu přibližně 689 °C.

## Dekodér

018B: čte se první ISO-TP rámec 10 09 41 8B 53 BB CC 00. BB & 1 = regenerace, BB & 2 = aktivní versus pasivní, CC*100/255 = normalizované kritérium. Rámec je NEÚPLNÝ, důležité stavové bajty však obsahuje.

22207D: uint16BE * 0,64 s (délka právě běžící regenerace).
222089: uint16BE * 7 s (doba od poslední regenerace, předběžné).
22208D: uint16BE / 10 km (vzdálenost od poslední regenerace).
22208B: uint16BE / 100 g (vypočtené saze).
22208C: int16BE / 100 g (naměřené saze; záporné výsledky vyžadují další ověření).
22449A/22449B: uint16BE / 10 - 273,15 °C (teplota A/B).
220809: surová hodnota 0287 během aktivní fáze, jinak 0000.

## Stavový automat

IDLE -> APPROACHING: kritérium >=85 %.
IDLE/APPROACHING -> ACTIVE: dva po sobě jdoucí rámce 018B signalizující ACTIVE; jednorázová hlasitá notifikace.
ACTIVE -> COOL_DOWN: dva po sobě jdoucí neaktivní/pasivní rámce. Neznamená dokončení!
COOL_DOWN -> COMPLETED: nezávislý reset vzdálenosti i času od poslední regenerace. Oba předchozí údaje musí být validní.
COOL_DOWN -> INTERRUPTED: po 90 sekundách s dostupnou ECU bez resetu čítačů. Pouze pravděpodobné přerušení.
ACTIVE nebo COOL_DOWN -> UNRESOLVED při odpojení. Při další jízdě upozornit na neověřený výsledek, ověřit stejný VIN a čítače.

## Predikce

Do ukončení: zbývající doba vůči mediánu předchozích dokončených cyklů; počáteční nízkokonfidenční referenční délka 1036 s z jediné jízdy.
Do spuštění: při dosažení >=80 % a kladném trendu nejméně 8 minut (100-current)/rychlost změny, jinak neznámé. Nejde o přesnou predikci ECU.

Potřebná další validace: úspěšná a přerušená regenerace při vypnutí motoru, stabilita času 222089, a přesné chování 018B po opětovném startu.


## Verze 1.0.4: oprava falešného přerušení 2. prosince

U reálné regenerace 2026-12-02 se nejprve objevila první pasivní indikace \`018B\` v **08:52:49.633 UTC**, již v **08:52:50.116 UTC** se \`222089\` vynuloval, druhá pasivní indikace byla v **08:52:51.224 UTC** a teprve **08:53:09.681 UTC** se resetoval \`22208D\` na 0,3 km. Starý algoritmus čekal na dvě pasivní indikace, potom přepsal původní vysoký časový čítač již resetovanou nulou a po 90 sekundách chybně oznámil přerušení. V1.0.4 eviduje maximum před resetem a příznaky obou resetů průběžně již v ACTIVE a zachová je i po přechodu do FINISH_PENDING.

Při \`FINISH_PENDING\` se do 120 sekund očekává potvrzení, ale samotný časový limit přejde pouze do \`UNRESOLVED\` a nikdy sám neoznámí přerušení. Potvrzení lze provést až při následující jízdě: u \`22208D\` z předchozí hodnoty alespoň 10 km na pod 2 km, u \`222089\` z předchozích alespoň 180 sekund na pod 45 sekund, obojí s dostatečně velkým poklesem a se zaniklou aktivní indikací. Pokud po dlouhé pauze s dostupnou ECU, čerstvým RPM a vysokými sazemi čítače pokračují bez resetu, lze oznámit pravděpodobné přerušení. Krátký BLE reconnect nikdy není novou jízdou.

Z minulého běhu mohou být ve SharedPreferences uloženy \`INTERRUPTED\` nebo \`UNRESOLVED\`. Nová verze při obnovení načte lokální SQL historické záznamy, hledá aktivní 018B a oba vysoká→nízká přechody před falešným upozorněním a může dodat auditní \`CORRECTED_COMPLETE\`. Starou chybně zaznamenanou událost ponechá. Vyhodnocení je omezeno dostupnou 30denní historií.
