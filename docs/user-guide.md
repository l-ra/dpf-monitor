# Uživatelský návod a release proces

## Instalace

Otevři [GitHub Releases](https://github.com/l-ra/dpf-monitor/releases) a stáhni přímo APK. Release APK je podepsaný stabilním keystore; pokud nebyl keystore nakonfigurován, vyjde testovací prerelease s debug APK. Debug podpis může být při každém CI běhu jiný, takže aktualizace může vyžadovat přeinstalaci aplikace.

## První spuštění

1. Při zapnutém zapalování a zaparkovaném vozidle připoj BLE OBDII adaptér (FFF0/FFF1/FFF2). Ukonči Car Scanner a jiné současně připojené aplikace.
2. DPF Monitor sám vyžádá Bluetooth a případně notifikační oprávnění, nabídne zapnutí Bluetooth a systémový výběr adaptéru.
3. Potom automaticky načte úplné VIN z ECU přes 0902 nebo 22F190. Bez validního VIN záměrně nepovolí sledování.
4. Po dokončení první konfigurace je automatické sledování zapnuto. Po další jízdě se aplikace může probudit při přítomnosti přiřazeného adaptéru; není nutné mít otevřenou hlavní obrazovku.

Nastav pro DPF Monitor v Androidu neomezenou aktivitu na pozadí, povol notifikační kanál „Hlasitá regenerace DPF“ a nastav hlasitost alarmů. Vypnutí Bluetooth, Force Stop či OEM úspory baterie mohou fungování blokovat.

## Rozhraní

**Přehled:** stav regenerace, kritérium, km/čas od poslední regenerace, vypočtené saze, teploty, uplynulá a odhadovaná zbývající doba aktivní fáze, ETA do dalšího spuštění.

**Grafy:** pět grafů z lokální databáze v rozsahu 24 h, 7 dní nebo 30 dní. Ve spodní části seznam událostí.

**☰ Nastavení:** export, přepínač automatického monitoringu, opětovné připojení, změna BLE adaptéru, oprávnění a informace o aplikaci.

## Upozornění

- Blížící se regenerace – odvozeno od normalizovaného kritéria nad 85 %, orientačně.
- Start aktivní regenerace – dva odpovídající rámce PID 018B a jednorázový hlasitý alarm.
- Potvrzení dokončení – vyžaduje reset čítačů vzdálenosti a času od regenerace.
- Pravděpodobné přerušení – ECU odpovídá, aktivní indikace zanikla bez resetu čítačů.
- Neověřený konec – ztráta spojení během regenerace; upozornění na další jízdě.

Nejde o certifikovanou součást vozidla. Nikdy nepokračuj v jízdě jen kvůli odhadu aplikace.

## Retence a export

Surová komunikace ELM327, odpovědi ECU, dekódované hodnoty i události se v SQLite uchovávají 30 dní. Starší záznamy se automaticky smažou při práci databáze a při spuštění aplikace.

V ☰ vyber Export diagnostiky · 30 dnů. Android zobrazí dialog pro vytvoření ZIP souboru v telefonu nebo na připojeném úložišti. Archiv obsahuje telemetry.csv, events.csv, communication.txt a README.txt. Obsahuje-li čtení VIN, může být VIN v exportu; archivy nesdílej veřejně.

## Automatický běh a restart telefonu

Companion Device Manager sleduje přítomnost přiřazeného adaptéru. AdapterPresenceService má při jeho výskytu spustit MonitorService (foreground service connectedDevice). BootReceiver obnovuje registraci přítomnosti při bootu a aktualizaci balíčku. Android nemusí automatiku povolit při Force Stop, vypnutém Bluetooth, ztracených oprávněních či omezeních výrobce. Spolehlivost je nutné ověřit na konkrétním telefonu a adaptéru.

Pokud ELM327 nedokáže dokončit ISO-TP při čtení VIN, bezpečné automatické navázání identity není možné a aplikace monitoring nespustí.

## GitHub Actions a verzování

Soubor release/version.txt určuje verzi ve formátu MAJOR.MINOR.PATCH. Push změny do main spustí workflow Versioned Android release, které kontroluje JUnit, sestaví APK, vypočte versionCode, vytvoří tag vX.Y.Z a GitHub Release s přímým .apk souborem.

Pro dlouhodobě aktualizovatelný release potřebuje GitHub Settings → Secrets and variables → Actions následující čtyři secrets:

- ANDROID_KEYSTORE_BASE64
- ANDROID_KEYSTORE_PASSWORD
- ANDROID_KEY_ALIAS
- ANDROID_KEY_PASSWORD

Vytvoření soukromého keystore na Linuxu:

    keytool -genkeypair -keystore dpf-monitor.jks -alias dpf-monitor -keyalg RSA -keysize 3072 -validity 10000
    base64 -w0 dpf-monitor.jks

Nastav base64 a odpovídající hesla/alias. Keystore bezpečně zálohuj a nikdy jej necommituj. Pokud chybí, workflow vytvoří testovací prerelease s dočasně podepsaným debug APK, nikoli stabilní release APK. Běžné Actions Artifacts se stahují jako ZIP; GitHub Release Assets obsahují přímé APK.

## Diagnostika

Pokud po prvním nastavení nefunguje ověření VIN, příčinou může být neúplná ISO-TP odpověď levného adaptéru. V takovém případě exportuj ZIP a porovnej komunikaci s logy webové PoC aplikace. V případě změny auta neobcházej kontrolu VIN ručním přepsáním identity.


## Automatický reconnect po skončení jízdy (verze 1.0.3)

Pokud po vypnutí zapalování ECU přestane odpovídat, aplikace nyní odděluje stav uspané ECU od ztráty BLE adaptéru a nevypíná monitorovací službu při pouhé CDM disappeared události. Když je adaptér příště dostupný, systémové BLE reklamy probudí aplikaci nebo již aktivní služba provede scan a reconnect.

**Nepřiřazuj adaptér znovu**, pokud je v diagnostice jen dočasný timeout. Nejprve zkontroluj stav v notifikaci nebo na hlavní obrazovce. Položka ☰ → Znovu připojit nyní skutečně restartuje GATT session. Pokud se BLE adresa změnila, aplikace ji smí obnovit pouze při jediném kandidátovi a shodném VIN z ECU.

Na Androidu povol aplikaci neomezený provoz na pozadí a zapnuté Bluetooth. Po restartu telefonu se registruje CDM i PendingIntent scan; explicitní Force stop jej však může do ručního otevření aplikace vyřadit. Vlastní nastavení baterie může ovlivnit dostupnost, proto proveď test další jízdy s uzamčeným telefonem a bez otevření aplikace.

Exporty obsahují VIN a přesné časy jízd: nepřidávej je do veřejného GitHubu. Při diagnostice chyb postačuje sdílet ZIP soukromě.


## Oprava 1.0.4 a diagnostický export

Při dokončení aktivní regenerace se nyní může krátce zobrazit **Ověřuji dokončení** a při nedostatečném důkazu **Neověřený konec**. Aplikace už nehlásí přerušení pouhým uplynutím 90 sekund. Pokud ECU později potvrdí oba resety čítačů, výsledek se změní na **Dokončeno**. Po prvním spuštění 1.0.4 může být historické chybné upozornění z v1.0.3 také automaticky opraveno na základě uložených dat; oprava se zobrazí jako CORRECTED_COMPLETE.

**Export diagnostiky (☰ → Export diagnostiky · 30 dnů)** obsahuje ZIP s telemetry.csv, events.csv, communication.txt a README.txt. Communication.txt od 1.0.4 obsahuje dva oddíly: BLE/ELM provozní log (pokud byl zaznamenán) a úplnou obnovu TX/RX provozu ze všech uložených diagnostických vzorků. Proto obsahuje data i tehdy, když starší verze nevytvořila žádný samostatný komunikační log. Oba oddíly se mohou překrývat. Data mají retenci 30 dnů. Archiv může obsahovat VIN – do veřejného GitHubu jej nevkládej.


## Grafy a poslední výsledek regenerace (1.0.5)

Přepnutí 24 h, 7 dnů a 30 dnů nastaví skutečně různý vodorovný časový rozsah. Osa používá lokální čas telefonu; pro 24 h ukazuje hodiny, pro 7/30 dnů kalendářní data. Pokud export obsahuje například jen 82 minut aktuální jízdy, bude na 7denní/30denní ose pouze úzký úsek úplně vpravo – ne záznamy za celý týden nebo měsíc. Počet měření a čas prvního a posledního uloženého vzorku se ukazuje na stránce Grafy.

Graf **Aktivní regenerace (0/1)** zobrazuje ECU indikaci 018B, čítače 22208D a 222089 jsou oddělené. Graf 22207D může být po celou dobu nulový, pokud během dostupných měření regenerace nebyla aktivní. Křivka 22208C může být téměř konstantní kolem -10 g; tento údaj zatím není ověřen a byl oddělen od platného trendu vypočtených sazí 22208B.

Poslední výsledek regenerace a současný stav jsou oddělené informace. Pokud ECU nyní hlásí neaktivní regeneraci, dashboard tuto skutečnost sdělí i v případě, že se v předchozí verzi uložil neověřený historický závěr. Historické opravy jsou automatické, ale vždy musí existovat fyzické důkazy v databázi, případně předchozí potvrzená opravná událost. **Chybějící starší data se nevymýšlejí**. Výsledky regenerací a chybové události BLE/ECU mají na stránce Grafy vlastní přehledy.


## v1.0.6: výpadky měření a notifikace

Grafy nově propojují dobu mezi dvěma odečty vzdálenými přes 5 minut **přerušovaným úsekem stejné, ale tlumenější barvy**. Vodorovná část znamená *předpoklad poslední známé hodnoty*, svislá část u následujícího vzorku přechod k nové naměřené hodnotě. **Nelze z ní usoudit, že se fyzická hodnota DPF během celé mezery skutečně neměnila.** Spolehlivě naměřené části zůstávají plnou čarou. Přepínání 24 h, 7 a 30 dní ani hranice časové osy se nemění.

Statusová notifikace již neobnovuje každé čtyři sekundy nezměněný text. V průběhu připojení nebo jízdy se aktualizuje jen při změně toho, co by skutečně zobrazila (například fáze, dostupnost ECU, zobrazená minuta nebo km). Oznámení nově spuštěné regenerace se zvukem zůstává funkční. Android vyžaduje novou základní notifikaci při každém novém startu foreground služby.
