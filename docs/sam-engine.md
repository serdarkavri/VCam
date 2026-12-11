# Sam Engine

Amaç: Vcam fotoğrafını Samsung Kamera'nın fotoğrafına yaklaştırmak. Önce renk ve ton, sonra doku. Adımlar `ROADMAP.md` Faz 12'de.

Kural: yalnız kendi kodumuz. Samsung Kamera'nın kodu tersine çevrilmez, okunmaz, kopyalanmaz: kod Samsung'un telifi, bu repo public ve GPLv3. Hedef, Samsung'un fotoğraflarının nasıl göründüğüdür. Bu, aynı sahnenin iki fotoğrafı karşılaştırılarak ölçülür (siyah kutu).

## Fotoğraf çifti çekme

- Aynı sahne, aynı yer. Telefon bir yere dayalı ya da sehpada durur. Sahne hareketsizdir: iki çekim arasında kimse kıpırdamaz.
- Önce Samsung Kamera, Fotoğraf modu, 1x, 4:3. Hemen ardından Vcam, denenen mod, aynı lens, 4:3. Işık değişmeden, bir dakika içinde.
- Samsung'da filtre yok. Sahne iyileştirici hangi durumdaysa not edilir.
- Vcam v1.25.0 ve sonrası EXIF'i hep yazar: motor, ayarlar ve pozlama EXIF'ten okunur. Daha eski sürümde "Remove EXIF data after capture" kapalı olmalı.
- Işık çeşitleri: gün ışığı dış mekân, pencere ışığı iç mekân, sıcak lamba, loş, ters ışık. Ön ve arka kamera ayrı ayrı. Karede beyaz ya da gri bir yüzey ve cilt olması ölçümü güçlendirir.

## samfit

`tools/samfit/samfit.cpp`. Termux'ta derlenir; derleme ve kullanım dosyanın başında. Gradle derlemesine girmez.

Bir çift için yazdıkları:

- `pose`: Samsung karesinin Vcam karesine oturması (ölçek, dönme, ayna) ve `match`. 0.5 altında kareler örtüşmüyor demektir; `--view` hangi yamaların kullanıldığını gösterir.
- `patches`: iki fotoğrafta da düz olan 64x64 piksellik yamalar. `moved`: biri ötekine uymayan, yani iki çekim arasında hareket eden yamalar.
- `luma`: örtüşen alanda parlaklık p1/p50/p99.
- `tone`: Vcam parlaklığı (Y) karşılığında Samsung parlaklığı, artan eğri.
- `neutral`: Samsung'un gri verdiği yamalarda iki fotoğrafın R/G, B/G oranı (doğrusal) ve Lab a/b.
- `colour`: Samsung renk tonu (Lab hue) dilimlerinde doygunluk oranı, ton kayması (derece) ve açıklık farkı.
- `error`: ΔE76 ham hâli ve tek bir ton eğrisi + 3x3 matris uygulandıktan sonra. İkisi arasındaki fark, global bir dönüşümün ne kadarını açıklayabildiğini gösterir.
- `--samples`: yamalar CSV olarak (12.2 uydurması için).

## İlk ölçüm (2026-12-11)

Vcam v1.24.0, eller serbest çekim, kişi iki çekim arasında hareket ediyor. Yani veri kurala uygun değil, eğilim gösterir.

Ön kamera, sıcak lamba, 3 çift (`match` 0.60-0.65):

- Nötr duvar: Vcam R/G 1.12-1.13, B/G 0.87-0.92 (a +1.2..+2.1); Samsung R/G 0.99-1.01, B/G 0.89-0.92 (a -1.6..-0.8). Vcam griyi ~%12 kırmızı (pembe-sıcak) veriyor.
- Cilt (turuncu dilim): Samsung doygunluğu Vcam'inkinin 0.71-0.79'u, ton +3.5..+8 derece (daha sarı, daha az kırmızı), açıklık +2..+2.7.
- Ton: Samsung'un derin gölgesi daha koyu (Vcam Y 24-26 → Samsung 15-16), parlak alanı daha açık (154 → 163, 167 → 181). p1 Vcam 16-18 / Samsung 8-9, p99 160-172 / 172-187.
- ΔE76 ortalama 4.8-6.2; global ton + matristen sonra 1.8-2.1.

Arka kamera, 2 çift:

- `20261211_165947` / `IMG_20261211_165929` (`match` 0.61): nötr yakın (Vcam R/G 1.04 B/G 0.97, Samsung 1.06 / 1.00). Samsung parlak alanı belirgin açık (152 → 173, 171 → 196, 184 → 217; p99 190 / 229), gölge daha koyu (27 → 19).
- `20261211_165815` / `IMG_20261211_165802` (`match` 0.38, perspektif farklı, güvenilmez): Vcam nötrde sarı (B/G 0.82, Samsung 1.01).
- ΔE76 ortalama 7.8-8.0; global ton + matristen sonra 3.1.

Sonuç: farkın yaklaşık üçte ikisi global bir ton eğrisi ve renk dönüşümüyle kapanıyor. Kalanı yerel (yüz, yerel ton eşleme) ya da hizalama hatası. Arka kamerada parlak alan farkı tek bir sahneden genellenemez; sahneye bağlı olabilir (12.4).

## Sıcak lamba (2026-12-11 17:46-17:49)

- Arka: `20261211_174943` / `IMG_20261211_174952_295` (`match` 0.78, iyi çift). Nötr: Vcam R/G 1.19 B/G 0.85 (b +8.8), Samsung R/G 1.10 B/G 0.94 (b +3.7): Samsung lamba sıcaklığını biraz bırakıyor, Vcam daha sarı. Ton: gölge aynı (15 → 12), orta ve parlak alan Samsung'da +10..+16 açık (p50 138 / 153, p99 216 / 234). Sarı battaniye doygunluğu 1.07, ton +4.8 derece. ΔE76 6.8 → global sonrası 2.0.
- Ön: `20261211_174610` ile `IMG_20261211_174642_187`, `174906_793`, `174920_959` (`match` 0.23-0.40, el ile çekim, telefon ~8 derece dönmüş, yüz yaklaşmış: güvenilmez). Eğilim: Vcam griyi çok sıcak veriyor (R/G 1.25-1.30, b +11..+13; Samsung R/G 0.91, b -1). Samsung lambayı nötrlüyor. Vcam genelde daha açık (p50 ~100 / ~80), cilt daha doygun (Samsung/Vcam 0.54) ve daha açık (L -8.5).
- Ön, telefon sabit: `20261211_175515` / `IMG_20261211_175533_036` (`match` 0.52, yüz örtüşüyor, iyi çift; `175540_964` benzer sonuç verdi). Nötr: Vcam R/G 1.19 B/G 0.88 (a +3.1 b +6.6), Samsung R/G 0.95 B/G 0.95 (a -1.8 b +1.4). Ton: Samsung her yerde koyu (30 → 15, 55 → 30, 141 → 125, 183 → 167; p1 25 / 10, p50 84 / 67, p99 aynı). Cilt: Samsung doygunluğu 0.70, ton +6.7 derece (daha sarı), L -5.7. ΔE76 9.9 → global sonrası 2.0.

## 12.2 ilk uydurma (2026-12-11)

`samfit fit` ile. Veri yalnız sıcak lamba. Vcam kareleri Photon motorundan: JPEG kalitesi 98, Photon `JPG_QUALITY`. EXIF silindiği için VcamPlus mı Photon mu, ayırt edilemedi. Ön kamerada 4 sahne: `165650`, `170233`, `170353`, `175533`. Arka kamerada 2 sahne: `165929`, `174952`.

Model:
- Beyaz dengesi her sahnede ayrı. Samsung'un gri verdiği yamalardan doğrusal R ve B kazancı çıkarılır.
- Ton eğrisi ve griyi koruyan 3x3 matris her taraf için ortak.
- Doğrulama: her sahne, yalnız öteki sahnelerden uydurulan modelle ölçülür.

| sahne | R kazancı | B kazancı | ΔE ham | beyaz dengesi | + ton | + matris | hepsi ötekilerden |
|---|---|---|---|---|---|---|---|
| ön 165650 | 0.88 | 1.03 | 6.2 | 5.7 | 3.8 | 3.7 | 3.7 |
| ön 170233 | 0.88 | 0.99 | 4.9 | 4.2 | 2.0 | 2.0 | 2.2 |
| ön 170353 | 0.91 | 1.00 | 4.8 | 4.5 | 2.2 | 2.2 | 2.6 |
| ön 175533 | 0.80 | 1.09 | 9.9 | 7.7 | 6.6 | 6.6 | 7.6 |
| arka 165929 | 1.02 | 1.03 | 7.8 | 7.8 | 5.0 | 5.0 | 6.7 |
| arka 174952 | 0.93 | 1.11 | 6.8 | 5.8 | 3.7 | 3.9 | 6.0 |

Bulgular:
- Matris ölçülebilir bir katkı vermiyor. Renk farkı beyaz dengesiyle tondan geliyor. Ön kamerada cildin Samsung'dan doygun görünmesi de beyaz dengesiyle kapanıyor: model sonrası cilt doygunluk oranı 0.97, ton -0.9 derece. 12.3'te matris yok.
- Beyaz dengesi sahneye bağlı, sabit bir tabloya konamaz. Samsung sıcak lambayı nötrlüyor: ön kamerada gri R/G 0.95-1.01. Vcam'de aynı gri 1.12-1.25. Gün ışığında Vcam zaten nötr (v1.24.0 notu), aynı kazanç orada fotoğrafı maviye çevirir. 12.4 kuralı: Vcam'de kalan sıcak kayma ölçülür. Ön kamerada neredeyse tamamı alınır, arka kamerada yaklaşık yarısı. Arka 174952'de Samsung, Vcam kaymasının ln oranının ~%55'ini bırakıyor.
- Ton eğrisi taraftan tarafa farklı, sahneden sahneye tutarlı (Vcam Y → Samsung Y, beyaz dengesinden sonra):
  - Ön: 15→10, 24→15, 36→20, 54→39, 70→74, 124→134, 139→146, 152→164, 167→181. Gölge koyu, parlak alan açık.
  - Arka: 15→12, 27→19, 37→29, 53→56, 69→75, 88→95, 102→114, 118→131, 139→155, 151→167, 171→192, 184→207, 197→213, 213→229. Orta ton ve parlak alan açık.
- Ön 175533 daha loş bir oda. Samsung orada her tonu koyu veriyor (p50 67, Vcam 84), ortak eğri bunu açıklamıyor. Samsung loş sahneyi loş bırakıyor, Photon açıyor. Ton sahnenin parlaklığına bağlı (12.4). Bunun için pozlama bilgisi gerekir, yani EXIF'i açık çekim.
- 3B LUT bu veriyle uydurulamaz: renk çeşitliliği az, matris bile katkı vermiyor. Gün ışığı, pencere, loş ve ters ışık çiftleri eksik.

## 12.3 uygulama (v1.25.0)

- Ayarlar panelinde "Sam Engine" anahtarı. Yalnız VcamPlus motoruyla Gece ve PhotoFoto'da görünür. Ton eğrisi `photon-core/src/main/java/com/vcam/photon/SamTone.java`'da; `PhotonEngine.beforeEncode` onu vizör rengi eşlemesinden sonra, JPEG'den önce uygular.
- Eğriler 12.2'deki ön ve arka eğrinin noktaları. Noktalara (0,0) ve (255,255) eklenir, tekdüze kübikle (Fritsch-Carlson) birleşir. samfit iki nokta arasını düz çizgiyle birleştirdiği için noktalar arasında küçük fark olabilir; noktalarda aynıdır.
- Piksel başına: Y = 0.299 R + 0.587 G + 0.114 B (8 bit sRGB), kazanç = eğri(Y) / Y, üç kanal bu kazançla çarpılır, 255'te kesilir. samfit `Model::toned` ile aynı.
- Eğri değişirse `SamTone.VERSION` artar. EXIF Software "VcamPlus Sam N" eğri sürümünü gösterir.
- Doğrulama: çekim kuralıyla Samsung + Vcam (anahtar açık) çifti, sonra `samfit`. Beklenen: `tone` satırı köşegene yakın, ham ΔE düşer. Beyaz dengesi farkı kaldığı için ΔE 12.2 tablosundaki "+ ton" sütunundan yüksek kalabilir. Anahtar kapalı aynı sahne karşılaştırma için.

## v1.25.0 cihaz testi ve eğri sürümü 2 (2026-12-11 18:34-18:36)

- Ön kamera, loş oda, VcamPlus + Sam 1, ISO 343-913, 1/33 s. Kullanıcı: düşük ışıkta fotoğraf bozuk. 1:1 kesit: yüzde lekeler belirgin, siyah kazak dokusuz siyah. Eğri geri alınınca (`untone`: ters eğri, kazanç aynı) ikisi de büyük ölçüde kayboluyor. Sebep eğri: Vcam Y 54-70 arası eğim 2.5, gölge 36 → 20.
- Çift `20261211_183624` / `IMG_20261211_183604_967` (`match` 0.51). Sam 1 sonrası ton: 21→30, 37→49, 71→55. Yani Samsung gölgede daha açık, 60-70 arasında daha koyu. Eğri öncesi değerlerle: 20→13, 38→30, 53→49, 62→51, 80→83, 111→113, 172→182.
- Yeniden uydurma (`samfit fit`). Önde 4 sahne: `165650`, `170233`, `170353` ve eğrisi geri alınmış `183604`. `175533` dışarıda: Samsung orta tonu da koyu veriyor (141→125), bu pozlama farkı. Onu katınca ötekilerin tahmini kötüleşiyor (`183604` için 2.5 yerine 3.0).
- Ön, beyaz dengesinden sonra: 15→10 23→15 37→30 53→52 70→74 88→94 109→113 122→133 139→147 152→164 166→183 180→194. Arka eğri aynı.
- Yumuşatma: noktaların köşegenden farkı 1-2-1 (uçlar kalır), sonra tekdüze kübik. Bin medyanlarının dalgası (önde 109-152 arası eğim 0.8 ile 1.5 arasında gidip geliyor) ciltte yerel kontrast oynaması yapardı. Ortalama ΔE (sahnenin kendi beyaz dengesiyle / onsuz), eğrisiz → v1 → v2:
  - `183604`: 3.9/4.2 → 3.1/3.5 → 2.4/2.9
  - `165650`: 5.7/6.2 → 2.9/4.0 → 3.1/4.3
  - `170233`: 4.2/4.9 → 2.1/3.4 → 2.1/3.5
  - `170353`: 4.5/4.8 → 2.1/3.0 → 2.0/3.0
  - `175533`: 7.7/9.9 → 4.1/6.1 → 7.0/9.2 (dışarıda bırakılan pozlama farkı)
  - Arka `165929`, beyaz dengesi yok: 7.8 → 3.8 → 4.0. `174952`: 6.8 → 5.4 → 5.3.
- En dik eğim önde 2.5 → 1.33, arkada 1.88 → 1.44.
- Ders: eğri yalnız ΔE ile seçilmez. Bin medyanları dalgalı. Dik bir parça, loşta birleştirmenin bıraktığı gürültüyü büyütür. Eğim 1.5'i geçmesin.

