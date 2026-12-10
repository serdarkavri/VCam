# Vcam yol haritası

Durum: [ ] bekliyor, [~] sürüyor, [x] bitti. Sıra önemli: bir adım bitmeden sonrakine geçme.

## Faz 0: Temel
- [x] 0.1 Proje dosyaları: `CLAUDE.md`, `AGENTS.md`, `MEMORY.md`, `ROADMAP.md`, `CHANGELOG.md`
- [x] 0.2 Kimlik: `applicationId` `com.vcam.app`, uygulama adı "Vcam", debug eki `.debug`
- [x] 0.3 İmza: kendi keystore'u, GitHub Secrets, `keystore.properties` CI'da üretilir
- [x] 0.4 CI: derleme + imzalı release APK, tag ile GitHub Releases, notlar `CHANGELOG.md`'den
- [x] 0.5 İlk sürüm `v1.0.0` yayını, S25 Ultra'ya kurulum testi

- [ ] 0.6 Foto↔Video geçişinde rebind'i kaldır (üç use case birlikte bağlı, `isSessionConfigSupported` ile doğrula, olmazsa eski yola düş). Neden: S25 Ultra'da geçişte vizör donup bulanıklaşıyor.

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
- [ ] 4.1 RAW/DNG çekim
- [ ] 4.2 Keskinleştirme, ton eğrisi, renk boru hattı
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
- [ ] 7.4 Düşük ışıkta normal fotoğraf Photon motorundan
- [~] 7.5 Beyaz dengesi seçici (sarı-yeşil ton), v1.5.8 cihazda ayar uygulanıyor, loş iç mekân testi bekliyor. HAL'de renk sıcaklığı/ton (CCT) modu yok, otomatik düzeltme yapılmadı
- [ ] 7.6 Video kalitesi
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

## Faz 9: Vcam Engine (Rust + C++, Photon'u temel alır, her cihazda çalışır)
- [x] 9.1 Altyapı: `:vcam-engine` (Rust çekirdek `vcam-engine/rust`, C++ JNI `vcam-engine/src/main/cpp`, CI'da `cargo test`), "Vcam Engine test" düğmesi, "Photon Engine" anahtarı (önbellek silinir, uygulama yeniden başlar) (v1.12.0)
- [~] 9.2 RAW foto hattı: hizalama/birleştirme, lens gölgesi, beyaz dengesi, renk matrisi, demosaic, ton eşleme, keskinleştirme; "Vcam Engine" anahtarı açıkken Gece/PhotoFoto bu motorla (v1.13.0, cihaz testi bekliyor). Eksik: bracketing. v1.13.1: kareler birleştirmeden sonra bırakılır, EXIF yazılır
- [ ] 9.3 Düşük ışıkta normal fotoğraf (7.4) Vcam Engine ile
- [ ] 9.4 Video: gürültü azaltma ve ton (YUV, kare kare)

## Faz 10: VCam Engine+ (saf C++ çekirdek, CPU + GPU, amiral ve güncel orta segment)
- [x] 10.1 Hizalama + frekans uzayı birleştirme (HDR+ makalesi), CPU, ölçüm testi (v1.14.0)
- [x] 10.2 C++ son işleme: yönlü demosaic, pozlama kaynaştırma, renk gürültüsü, unsharp (v1.14.0)
- [~] 10.3 Uygulama: JNI, "VCam Engine+" anahtarı, Gece/PhotoFoto (v1.14.0, cihaz testi bekliyor)
- [ ] 10.4 Vulkan GPU: birleştirme ve son işleme compute shader'larda
- [ ] 10.5 Ultra HDR çıktı (gain map), 10 bit fotoğraf
- [ ] 10.6 50 MP RAW (maximum resolution)
- [~] 10.7 Cihazda Photon ile A/B: aynı sahne, detay ve gürültü. İlk tur: Engine+ aşırı parlak, yumuşak, gece mor gölge; Photon arka kamerada iyi
- [~] 10.8 Vizör görünümünü fotoğrafa taşıma, ön kamerada kısa poz, piksel altı hizalama (v1.15.0, cihaz testi bekliyor)
