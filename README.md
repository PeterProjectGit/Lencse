# Lencse 📷✦

Saját kamera app egy **Samsung Galaxy Z Fold 5**-re, amelynek elromlott a hátsó fő kamerája.
A többi lencsét (0.6× ultraszéles, 3× tele, szelfi) használja, és minden más szempontból is
jobb akar lenni egy sima kamera appnál – mert a miénk. 💗

## Mit tud

- **GPU-s képút**: az előnézet, a filterek, a videó és a kész fotó mind ugyanazon a GLSL-kódon megy
  (`Shaders.kt`), így pont azt kapod a képen, amit láttál – és a processzor pihen.
- **Lencsék közötti folytonos zoom**: a 0.6× 3×-ig vág, csippentésre / hangerő gombra átadja a 3× telének
  (és vissza); váltáskor a kép kimerevedik és átúszik.
- **Villámgyors exponálás**: Natúr filterrel a kamera JPEG-je érintetlenül mentődik; filterrel a GPU dolgozik
  a háttérben, közben lehet tovább fotózni.
- **Samsung-féle feldolgozás** kapcsoló: Camera2 Extensions (Auto/HDR/Éjszakai), ahol a lencse engedi.
- **12 normál filter** (Natúr, Claude, Portra, Chrome, Cine 800T halationnel, Velvia, Kodachrome, Polaroid,
  Y2K, Álom, Tri-X, Noir) a lencsékre mért árnyék-kalibrációval.
- **TRIP mód** (dupla koppintás a forgó gombon): élő fraktál-univerzum (Mandelbrot-spirál, Julia-tánc,
  Olvadás, Kali-toll, Aura-köd), alakváltó ablak a kamerára fénytöréssel, mindig ellenszínű exponáló,
  szivárványhullám fotózáskor, és 10 „másik univerzum” filter (hőkamera, Aerochrome, aura, folyékony,
  kaleidoszkóp, holo, szolarizált, fraktálbőr, kromaszellem, negatív univerzum).
- **Rázós lámpa**: erős rázás → fehér kijelző-lámpa fényerő-tárcsával; a „lyuk”-gombon át az RGB-lámpa
  látszik, rugós, ráközelítő átmenettel. Újabb rázás → vissza a kamerához.
- **QR**: Google ML Kit, mindig figyel; a kódot a megfelelő appban nyitja meg (BudapestGO, böngésző,
  Wi-Fi, tárcsázó, térkép, névjegy…).
- **Villámgyors szkenner** (`ScanActivity`) a BudapestGO-widget „Scan” gombjára.
- **Lencse-őr** (kisegítő szolgáltatás): letakarja az Instagram kameraváltóját, kilépteti az appokat a hibás
  kameráról – takarékosan, csak ablakváltásra és kattintásra ébred.
- Kompakt elrendezés kis / felugró ablakban, 3 választható ikon, felirat és dátumbélyeg a képre.

## Építés

```
# Android SDK (platform 36, build-tools 36) + JDK 17+
echo "sdk.dir=/útvonal/android-sdk" > local.properties
gradle assembleRelease      # aláírás: ../keystore.properties vagy LENCSE_KEYSTORE_PROPS (NINCS a repóban)
```

A Fold 5 kamera-kiosztása: `2` = 0.6× ultraszéles, `0` + fizikai `6` = 3× tele, `1` = szelfi.
A fizikai `5` (fő kamera) hibás – az app soha nem kéri.

Az ikonokat az `art/icon.c` rendereli (C, szuperszamplingolva).
