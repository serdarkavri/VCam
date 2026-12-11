# Sam Engine

Amaç: Vcam fotoğrafını Samsung Kamera'nın fotoğrafına yaklaştırmak. Önce renk ve ton, sonra doku. Adımlar `ROADMAP.md` Faz 12'de.

Kural: yalnız kendi kodumuz. Samsung Kamera'nın kodu tersine çevrilmez, okunmaz, kopyalanmaz: kod Samsung'un telifi, bu repo public ve GPLv3. Hedef, Samsung'un fotoğraflarının nasıl göründüğüdür. Bu, aynı sahnenin iki fotoğrafı karşılaştırılarak ölçülür (siyah kutu).

## Fotoğraf çifti çekme

- Aynı sahne, aynı yer. Telefon bir yere dayalı ya da sehpada durur. Sahne hareketsizdir: iki çekim arasında kimse kıpırdamaz.
- Önce Samsung Kamera, Fotoğraf modu, 1x, 4:3. Hemen ardından Vcam, denenen mod, aynı lens, 4:3. Işık değişmeden, bir dakika içinde.
- Samsung'da filtre yok. Sahne iyileştirici hangi durumdaysa not edilir.
- Vcam'de "Remove EXIF data after capture" kapalı olsun: motor ve ayarlar EXIF'ten okunur.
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
