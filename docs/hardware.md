# Donanım desteği

Hangi cihazda hangi Vcam özelliğinin çalıştığı. Doğrulanmış cihaz şimdilik yalnız Samsung Galaxy S25 Ultra (SM-S938B, Snapdragon 8 Elite, Android 17).

## Gece ve PhotoFoto (PhotonCamera motoru)

Uygulama sekmeyi yalnız şu koşullar sağlanırsa gösterir (`CamConfig.isPhotonSupported`):

- **İşlemci mimarisi arm64-v8a.** Motorun yerel kütüphaneleri yalnız bu mimari için derleniyor. 32 bit telefonlar ve x86 öykünücüler dışarıda.
- **Kamera RAW veriyor.** CameraX'in `OUTPUT_FORMAT_RAW` desteği, yani Camera2 `RAW` yeteneği. Birçok A serisi ve eski telefonda ön kamera ya da tüm kameralar RAW vermez.
- **Normal uygulama ekranı.** Kilit ekranı ve başka uygulamanın açtığı çekim ekranında yoktur.

Sekme görünse de çekimin düzgün çıkması için ayrıca şunlar gerekir:

- **Vulkan 1.0 compute.** Kareleri birleştirme ve işleme GPU'da, Vulkan gölgelendiricileriyle yapılıyor. Sürücü pipeline'ları kuramazsa çekim "Vulkan pipelines are unavailable" hatasıyla biter. Ayarlardaki "Photon engine test" bunu sınar.
- **Sağlam bir GPU sürücüsü.** Eski Adreno 6xx sürücülerinde (ör. 7-8 nm Snapdragon 7xx'li A serisi) gölgelendiriciler hata vermeden boş sonuç üretebiliyor. Sonuç siyah fotoğraf olur. Kullanıcının A serisi telefonunda görülen buydu.
- **Bellek.** 12 MP RAW kare başına ~24 MB. 15 karelik gece çekimi işlenirken ~0.5-1 GB bellek tutar. 6 GB altı RAM'li telefonlarda motor bellek yetmediği için başarısız olabilir.
- **İşlem gücü.** S25 Ultra'da işleme 1.6-2.1 s sürüyor. Orta sınıf bir telefonda bunun birkaç katı beklenir.

Yakınlaştırmada (PhotoFoto 0.6x, 3x, 5x) ayrı lens kullanmak için kameranın mantıksal çoklu kamera olması ve fiziksel lenslerin RAW vermesi gerekir. Değilse yakınlaştırma ana lensin RAW karesinden kırpılır.

## Samsung tags

- Ayar yalnız üreticisi Samsung olan cihazlarda görünür.
- Bir tag ancak kamera onu `availableCaptureRequestKeys` içinde listeliyorsa kullanılır. Listelenmeyen tag isimle kurulmaz.
- Fotoğraf tag'leri (`enableMFNR`, `enableQLL`) Qualcomm (Snapdragon) kamera hattına ait, Exynos'lu Samsung'larda yok.
- 60 fps video tag'leri ve gizli 20/90 kamera id'leri modele göre değişir. Kullanıcının A serisi telefonunda hiçbiri listelenmedi, bu yüzden "Samsung tags" mesajı çıkmadı.

## VcamPlus

Photon motorunun üstünde çalışır, donanım koşulları Gece ve PhotoFoto (Photon) ile aynı: arm64, Vulkan, RAW veren kamera. Renk tablosu S25 Ultra ölçümlerine göre; başka telefonlarda ön kamera renkleri farklı çıkabilir.
