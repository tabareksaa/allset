# AllSet Android uygulaması

Bu klasör, web sayfası değil; Kotlin ve Jetpack Compose ile yazılmış yerel Android Studio projesidir. Arayüz Android bileşenleriyle çizilir.

## Android Studio'da açma

1. Android Studio’yu aç.
2. **File → Open** seç.
3. `outputs/allset-android` klasörünü seç (içindeki `settings.gradle.kts` dosyasının bulunduğu klasör).
4. Gradle eşitlemesi tamamlanınca üstteki **Run ▶** düğmesine bas.
5. Bir Android emülatörü seçebilir veya USB hata ayıklaması açık Android telefon bağlayabilirsin.

İlk açılışta **Sync Now** düğmesine bas. Android Studio, Android SDK 37 ile gerekli Gradle ve Compose bileşenlerini indirebilir; kurulum penceresi çıkarsa **Install / Accept** ile devam et. Proje güncel Android Gradle Plugin 9.5.0 ve Gradle 9.6.0 kullanıyor; eski Studio sürümü yükseltme isteyebilir.

Compose ekranları Kotlin ile yazılmıştır. Proje sürümleri, Android’in güncel Compose kurulumundaki Kotlin 2.4.10 ve Compose BOM 2026.11.01 ile eşleştirilmiştir.

## Backend ile kullanma

Önce `../allset-backend/start.command` dosyasına çift tıklayıp API'yi açık bırak. Ardından uygulamayı emülatörde aç: hesap oluşturma/giriş, gruplar, davetli üyeler, işletme adisyonları, QR üretimi, eşit ve ürün/adet bazlı bölüştürme ve ödeme talepleri bu API ile veritabanında saklanır.

Uygulama API adresi `app/src/main/java/com/allset/mobile/Api.kt` içinde ayarlanır. Emülatör, Mac'teki sunucuya `10.0.2.2` adresinden ulaşır. Sunucu kurulum adımları ve API açıklaması `../allset-backend/README.md` dosyasındadır.

Telefon kamerası `allset://bill/KOD` QR içeriğini uygulamaya yönlendirir. Phantom cüzdan imza doğrulaması ve Solana escrow programı henüz deploy edilmediğinden, uygulama ödeme veya iade olmuş gibi davranmaz. Gerçek Devnet ödemeleri için bu parçaların ayrıca yapılandırılması gerekir.
