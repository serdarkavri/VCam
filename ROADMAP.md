# Vcam yol haritası

Durum: [ ] bekliyor, [~] sürüyor, [x] bitti. Sıra önemli: bir adım bitmeden sonrakine geçme.

## Faz 0: Temel
- [x] 0.1 Proje dosyaları: `CLAUDE.md`, `AGENTS.md`, `MEMORY.md`, `ROADMAP.md`, `CHANGELOG.md`
- [x] 0.2 Kimlik: `applicationId` `com.vcam.app`, uygulama adı "Vcam", debug eki `.debug`
- [x] 0.3 İmza: kendi keystore'u, GitHub Secrets, `keystore.properties` CI'da üretilir
- [x] 0.4 CI: derleme + imzalı release APK, tag ile GitHub Releases, notlar `CHANGELOG.md`'den
- [x] 0.5 İlk sürüm `v1.0.0` yayını, S25 Ultra'ya kurulum testi

- [~] 0.6 Foto↔Video geçişinde rebind'i kaldır (üç use case birlikte bağlı, `isSessionConfigSupported` ile doğrula, olmazsa eski yola düş). Neden: S25 Ultra'da geçişte vizör donup bulanıklaşıyor. v1.28.0: ayar panelinde "Seamless photo/video switch" anahtarı (16:9 foto, video oturumu ayarları), cihaz testi bekliyor.

## Faz 1: Ultra HDR fotoğraf
- [x] 1.1 Desteği sorgula: `ImageCaptureCapabilities` çıktı biçimleri, API 34+
- [x] 1.2 `ImageCapture.setOutputFormat(JPEG_ULTRA_HDR)` + ayar anahtarı
- [x] 1.3 `ImageSaver` kırpma/EXIF silme yolunu gain map için uyarla
- [ ] 1.4 Galeri/önizlemede HDR gösterim (`COLOR_MODE_HDR`)

## Faz 2: HDR video
- [x] 2.1 `VideoCapabilities.getSupportedDynamicRanges()` sorgusu
- [x] 2.2 HLG10 (HDR10 varsa) + HEVC, kaliteler dinamik aralığa göre
- [x] 2.3 Muxer/EIS/feature group etkileşimi: HDR ön+arka algılanıyor
- [~] 2.5 60 fps (ön+arka, 4K dahil), v1.3.0 cihaz testi bekliyor
- [ ] 2.4 Oynatıcıda HDR gösterim

## Faz 3: Gece modu
- [x] 3.1 S25 Ultra'da CameraX Extensions (Gece/HDR/Portre/Otomatik) yok: sekmeler görünmüyor. Gece modunu kendimiz yazacağız.
- [ ] 3.2 Çoklu kare yakalama + hizalama + birleştirme (NDK, C++/NEON)
- [ ] 3.3 Ton eşleme, gürültü azaltma
- [~] 3.4 Uzun pozlama için Camera2 interop (süre/ISO)

## Faz 4: Görüntü işleme
- [~] 4.1 RAW/DNG çekim. v1.28.0: CAMERA modunda "RAW (DNG)" anahtarı, JPEG yanında DNG, cihaz testi bekliyor
- [~] 4.2 Keskinleştirme, ton eğrisi, renk boru hattı (`:vcam-render` Rust RAW v0.6.1, v1.36.10: paralaks korumalı `collect_pairs`, `blend` geçişi, `vf_pedestal` sis tabanı, `3x3` `d_struct`, 8 geçişli bilateral, `0.74` makro HDR sönümleme, ortak gölge mavi/mor + macenta cilt temizliği, `NightCapturer` `lowLatency` pozlama kilidi; S25 Ultra cihaz testi bekliyor)
- [ ] 4.3 Varsayılanları gözden geçir (`selectHighestResolution`, `photoQuality`)

## Faz 5: Temizlik
- [ ] 5.1 JVM unit testleri (saf mantık)
- [ ] 5.2 `CamConfig`/`MainActivity` parçalama
- [ ] 5.3 Kaynak paketi `app.grapheneos.camera` → `com.vcam.app` (isteğe bağlı)

## Faz 6: PhotonCamera motoru (karar: Vcam taban, Photon `photon/` alt modülü, GPLv3)
- [x] 6.0 Lisans GPLv3'e çevrildi (`LICENSE`, `NOTICE.md`), `photon/` git submodule (fork `serdarkavri/PhotonCamera`, dal `dev`)
- [x] 6.1 Derleme kanıtı: `:photon-core` + `:photon-circularbar` kütüphane modülleri CI'da derleniyor (Java + NDK 27, yalnızca arm64-v8a, release AAR ~45 MB). Uygulama henüz bağlı değil
- [x] 6.2 `com.vcam.photon.PhotonEngine` giriş noktası, `:app` bağlandı (v1.4.0). S25 Ultra'da "Photon engine test" OK
- [x] 6.3 "Gece" sekmesi: CameraX RAW 8 kare + `TotalCaptureResult` → `PhotonEngine.process` (v1.5.0). v1.5.3 uzun pozlama + 15 kare (3.4), S25 Ultra'da çalışıyor (parlak, detaylı). Eksik: bracketing, gyro verisi, yakınlaştırma
- [~] 6.5 PHOTOFOTO modu: Photon fotoğraf modu (en çok ~1/15 s, ışığa göre 8-15 kare), ön+arka, v1.6.0 cihaz testi bekliyor. Eksik: yakınlaştırma, jiroskop
- [ ] 6.4 Photon özellikleri tek tek: RAW/DNG, manuel/pro mod, galeri, cihaz profilleri
- Güncelleme: `gh repo sync serdarkavri/PhotonCamera -b dev` sonra `git submodule update --remote photon`

## Faz 7: Hız ve kalite (A planı: Vcam taban)
- [x] 7.1 Açılış: kamera uzantı sorgusunu beklemez, `initializeCamera` tek sefer (v1.5.4)
- [x] 7.2 Uygulamaya dönüşte kamera bir kez kurulur (v1.5.4, arka plana geçince unbind)
- [x] 7.3 Gece: ayrı Camera2 burst yolu (`NightBurst`, v1.5.5) S25 Ultra: basıştan önizlemeye 5.8 s (önce ~18 s); geri sayım v1.5.6
- [~] 7.4 Düşük ışıkta normal fotoğraf Photon motorundan. v1.28.0: CameraX "Low light boost" anahtarı (önizleme ve video), cihazda HAL desteği bilinmiyor
- [~] 7.5 Beyaz dengesi seçici (sarı-yeşil ton), v1.5.8 cihazda ayar uygulanıyor, loş iç mekân testi bekliyor. HAL'de renk sıcaklığı/ton (CCT) modu yok, otomatik düzeltme yapılmadı
- [~] 7.6 Video kalitesi. v1.28.0: "Slow motion" anahtarı (CameraX yüksek hızlı oturum, 30 fps kayıt), cihaz testi bekliyor
- [~] 7.7 Doğal işleme anahtarı (keskinleştirme/gürültü azaltma kısılır), v1.5.8 cihazda ayar uygulanıyor, sabit sahne kıyası bekliyor

## Faz 8: PhotoFoto genişletme (kullanıcı isteği 2026-12-10)
- [x] 8.1 Ön kamera ayna: Photon zaten aynalıyordu, Vcam EXIF ile geri çeviriyordu (v1.7.0)
- [x] 8.2 PhotoFoto lens seçimi: 0.6x UW, 3x ve 5x fiziksel lens (`setPhysicalCameraId`), ara oranlar RAW kırpma (v1.7.0, kullanıcı: çalışıyor). 2x ana sensörün 12 MP RAW'ından kırpma, 3 MP çıkar; 50 MP RAW (maximum resolution) sonra
- [x] 8.3 PhotoFoto gelişmiş dinamik aralık: Photon "Normal" bracketing, her 3. kare 4x ışık (v1.8.0, kullanıcı: çalışıyor)
- [~] 8.4 Beklemesiz Photon. Ara adım v1.9.0: "Low latency" anahtarı (kamera CameraX'ten hemen devralınır, ölçüm önizlemeden, ısınma 2 kare), cihazda ölçüm bekliyor. Son adım: Camera2 oturumu açık kalır (önizleme + RAW), deklanşörde CameraX değişimi yok
- [ ] 8.5 8.4 yolu normal CAMERA modunda ön ve arka kamerada
- [ ] 8.6 CAMERA modunda 1x/3x/5x renk sıçraması ve düşük ışıkta 5x kararması (5x f/3.4, analog ISO en çok 226)
- [x] 8.7 10x üstü dijital yakınlaştırma: yapılmayacak, kullanıcı 10x'te kalmayı seçti (HAL üçüncü taraf uygulamaya en çok 10x veriyor)
- [~] 8.10 "Samsung tags" anahtarı: video 60 fps vendor yolu + fotoğrafta QTI `enableMFNR`/`enableQLL` oturum tag'leri (v1.11.0, cihazda etkisi bilinmiyor)
- [~] 8.9 Gece/PhotoFoto "Vcam white balance": RAW kareden kendi beyaz noktamız, Photon'a elle WB isteğiyle verilir (v1.10.0, cihaz testi bekliyor)
- [~] 8.8 Gece/PhotoFoto vizörde hareketli bulanıklık animasyonu, deklanşörden işleme bitene kadar (v1.9.0, cihaz testi bekliyor)

## Faz 14: NPU denoise (kullanıcı isteği 2026-12-14)
- [~] 14.1 NPU denoise her fotoğraf modunda, bağımsız `:npu-denoise` modülü (v1.31.0; v1.36.10: `NaN`/`Inf` temizliği, `32x32` DC kayma çıkarma, koyu blok kısma, parlaklık orantılı luma/kroma sınırı; S25 Ultra cihaz testi bekliyor). Önceki kod `backup-before-revert` dalında (S2Engine ile birlikteydi)

## Faz 15: Material 3 Expressive arayüz (kullanıcı isteği 2026-12-15)
Hedef: tüm uygulama Pixel Kamera'nın son (10.1) Material 3 Expressive arayüzü baz alınarak. Views + Material 1.14.0, Compose yok. Karar kaydı ve Pixel kaynakları `docs/m3e.md`. Her adımda `tools/resvalidate` ile yerel kaynak doğrulaması, cihazda ekran görüntüsü.
- [~] 15.1 Temel: Expressive temalar, dinamik renk, stil jetonları, cümle yazımı mod adları (v1.34.0, cihaz testi bekliyor)
- [~] 15.2 Vizör: deklanşör, yan düğmeler, mod şeridi, üst ok, kayıt süresi, `LoadingIndicator`, fotomaton animasyonu (v1.34.0, cihaz testi bekliyor)
- [~] 15.3 Hızlı ayar paneli: şekil dönüşümlü düğmeler (kare → daire), 28dp konteyner, parçalı liste, "More settings" sağ üstte (v1.35.0, cihaz testi bekliyor)
- [~] 15.4 Ayarlar sayfası: küçülen orta başlık, gruplu satırlar, ikonlu anahtarlar, "Diagnostics" bölümü (v1.35.0, cihaz testi bekliyor)
- [ ] 15.5 Galeri, video oynatıcı, QR sonuç penceresi, diyaloglar
- [~] 15.7 "Liquid Glass" ek ayarı (kullanıcı isteği 2026-12-15): ayar kutusu, ok düğmesi ve kamera çevirme düğmesi canlı vizörü kıran cam yüzey olur, varsayılan kapalı (v1.36.0, cihaz testi bekliyor). Mod şeridi siyah zeminde durduğu için cam yapılmadı
- [ ] 15.6 Yakınlaştırma çipleri, vizör çubukları, QR düğmeleri, yay animasyonları, erişilebilirlik ve büyük ekran gözden geçirme

## Faz 11: VcamPlus (Photon tabanlı, kullanıcı isteği 2026-12-10)
- [~] 11.1 Motor, anahtar, "VcamPlus Test" (v1.16.0, cihaz testi bekliyor)
- [~] 11.2 Renk: ön kamera Samsung tonları (LUT), arka kamerada hafif gölge. v1.17.0: ön kamerada sıcak cilt, koyu orta ton ve siyah noktası, yerel kontrast. v1.18.0: yumuşak siyah, gölge cilt ve dudak rengi, parlak alanda renk solması (cihaz testi bekliyor). v1.24.0: renk vizör karesinin ortalamasına eşlendi; beyazı nötr yapmadı (arka sarı-yeşil, ön turuncu cilt). v1.26.0: fotoğraf vizöre hücre hücre hizalanır, nötr ağırlıklı beyaz dengesi + 3x3 renk matrisi (ton Photon'da kalır), rapor EXIF açıklamasında, cihaz testi bekliyor
- [~] 11.3 Hız: kısa burst, erken işleme, hemen vizör (v1.16.0). Cihazda deklanşörden dosyaya: VcamPlus ön 2.6-3.2 s, arka 4.0-5.3 s; Photon ön 5.1 s, arka 5.2-6.4 s. Hedef ~1.5 s; ölçülen Photon işleme tek başına ~2.3 s (birleştirme 1.4, render 0.7), altına inmek için 11.4 gerekir
- [~] 11.4 Camera2 oturumu açık kalır (önizleme + RAW halka tamponu, sıfır gecikme), birleştirme kareler gelirken başlar. Üç adım:
  - [~] 11.4a Gece/PhotoFoto'da kamera Vcam'in Camera2 oturumunda açık kalır (vizör + RAW akışı, CameraX bağlanmaz), burst açık oturumdan çekilir, vizör çekim boyunca akar. Anahtar "Keep camera open" (v1.30.0, cihaz testi bekliyor). Ana lens dışı (0.6x, 3x, 5x) eski yoldan
  - [ ] 11.4b RAW halka tamponu: deklanşörden önceki kareler (ZSL), PHOTO stilinde vizör pozuyla
  - [ ] 11.4c Birleştirme kareler gelirken başlar (Photon HDRX'te değişiklik)
- [~] 11.5 Normal (CAMERA) modda beyaz dengesi kilidi anahtarı (v1.17.0, cihaz testi bekliyor)
- [~] 11.7 VIEWFINDER modu: vizör karelerinden (ImageAnalysis YUV, 4:3'te 4000x3000) 5 kare hizalama + hayalet elemeli birleştirme, C++ `libvcamstack`, AE/AWB kilidi (v1.21.0: renk, ayna ve kumlanma cihazda iyi, ince doku yumuşak). v1.22.0 netlik: en büyük YUV, merkez ağırlıklı 1:1 hizalama, sürekli ağırlık, yalnız Y USM, 4 kare (cihazda: düşük ışıkta doku hâlâ yumuşak, sebep HAL gürültü azaltması). v1.23.0: çekimde HAL NR MINIMAL, gürültüye göre birleştirme eşiği ve keskinleştirme, 6 kare (cihaz testi bekliyor)
- [~] 11.6 Yüz öncelikli parlaklık: burst isteğinde yüz algılama, gölgedeki yüz için kaldırma tablosu (v1.19.0, ön kamera; cihazda yüz algılama ve kaldırma doğrulandı. v1.20.0 kırmızılık/siyah düzeltmesi test bekliyor)

## Faz 12: Sam Engine (kullanıcı isteği 2026-12-11)
Hedef: Vcam fotoğrafı Samsung Kamera'nın renk, ton ve dokusuna yaklaşır. Yalnız kendi kodumuz. Samsung Kamera'nın çözülmüş kodu (`/storage/emulated/0/MT2/reverse/archives`) bilgi için okunabilir (kullanıcı kararı 2026-12-11): tag adı, tipi, değeri, işlem sırası alınır; kod kopyalanmaz. Hedef Samsung'un fotoğraflarıdır (siyah kutu ölçüm). Çekim kuralı ve ölçümler: `docs/sam-engine.md`.
- [x] 12.1 Ölçüm aracı `tools/samfit` (C++, Termux): Samsung + Vcam çiftini hizalar (ölçek, dönme, ayna), düz yamaları eşler, hareket edenleri ayıklar; ton eğrisi, nötr beyaz dengesi, renk dilimi başına doygunluk ve ton kayması, ΔE (ham ve global ton + matris sonrası), CSV örnekleri. İlk ölçüm 5 çift: ön kamerada Vcam griyi ~%12 kırmızı, cildi ~%25 doygun veriyor; global dönüşüm ΔE'yi 5-6'dan ~2'ye indiriyor
- [~] 12.2 Veri ve uydurma: `samfit fit` (sahne başına beyaz dengesi, taraf başına ton eğrisi ve griyi koruyan matris, her sahne ötekilerden uydurulan modelle doğrulanır). Sıcak lamba verisi (ön 4, arka 2 sahne): matris katkısız, fark beyaz dengesi ve tondan; ön ve arka ton eğrisi çıktı. Eksik: gün ışığı, pencere, loş, ters ışık çiftleri. 3B LUT bu veriyle uydurulamaz
- [~] 12.3 Uygulama: "Sam Engine" anahtarı, taraf başına ton eğrisi VcamPlus'ın son adımında (`PhotonEngine.beforeEncode`, `SamTone.java`, v1.25.0). v1.25.1: loşta yüzde leke ve ezik gölge düzeldi (ön eğri yeniden uyduruldu, eğriler yumuşatıldı, eğri sürümü 2). Cihaz testi bekliyor
- [~] 12.4 Sahneye göre değişen kısım: ISO duyarlı eğri sönümleme + parlak alan renk koruması + VcamPlus ton çakışması giderildi (v1.32.0, SamTone v3, cihaz testi bekliyor). Kalan: beyaz dengesi (Vcam'de kalan sıcak kayma ön kamerada neredeyse tamamen, arkada ~yarı alınır) ve sahne parlaklığına göre ton (loş sahneyi Samsung loş bırakıyor)
- [~] 12.5 Doku: `samfit` içine düz alan gürültüsü ve kenar keskinliği ölçümü (`texture` raporu) eklendi (v1.32.0); çift ölçümleri sonrası işleme adımı
- [~] 12.6 HAL vendor tag'leri: VcamPlus RAW'ı kameranın beyaz dengesi ve matrisiyle işlenir (v1.27.0). v1.27.0 cihazda hiç uygulanmadı: RAW-only burst sonucunda matris birim, `transformSwIsp` Vcam'e gelmiyor. v1.27.1 matrisi burst öncesi ısınma karesinden alır (cihaz testi bekliyor)

## Faz 13: Samsung işleme kütüphaneleri (kullanıcı kararı 2026-12-11)
Samsung Kamera'nın çoklu kare, AI ISP, yerel ton ve süper çözünürlük kütüphaneleri telefonda herkese açık native kütüphane. Vcam bunları `<uses-native-library>` ile telefondan yükler; APK'ya kopyalanmaz. Arayüz belgesiz C++; her One UI güncellemesi kırabilir. Kullanıcı lisans riskini (GPLv3 uygulama + kapalı Samsung kütüphanesi) kabul etti.
- [x] 13.1 Fizibilite: HAL `dynamicShotCondition`'ı Vcam'e veriyor (ölçüldü). "Samsung libraries test" (v1.29.0) S25 Ultra'da: 13 kütüphanenin hepsi yüklendi, motor nesneleri kuruldu ve bırakıldı, çökme yok
- [ ] 13.2 Kapı açıksa: `secLocalTMWrapper` (yerel ton) Photon çıktısına; sonra AI ISP / çoklu kare

## Faz 9 ve 10: Vcam Engine ve VCam Engine+ (iptal, v1.16.0'da kaldırıldı)
Cihazdaki fotoğraflarda başarısız bulundu (kullanıcı kararı 2026-12-10). Kod git geçmişinde: v1.15.0 etiketi.
