# AllSet Android uygulaması

Bu klasör, web sayfası değil; Kotlin ve Jetpack Compose ile yazılmış yerel Android Studio projesidir. Arayüz Android bileşenleriyle çizilir.

## Android Studio'da açma

1. Android Studio’yu aç.
2. **File → Open** seç.
3. `allset-android` klasörünü seç (içindeki `settings.gradle.kts` dosyasının bulunduğu klasör).
4. Gradle eşitlemesi tamamlanınca üstteki **Run ▶** düğmesine bas.
5. Bir Android emülatörü seçebilir veya USB hata ayıklaması açık Android telefon bağlayabilirsin.

İlk açılışta **Sync Now** düğmesine bas. Android Studio, Android SDK 37 ile gerekli Gradle ve Compose bileşenlerini indirebilir; kurulum penceresi çıkarsa **Install / Accept** ile devam et.

## Phantom ve ödeme

Uygulama Phantom Android uygulamasını resmi şifreli deep link akışıyla açar. Cüzdan bağlantısında mesaj imzalanır; ödeme, iade ve işletmeye aktarım işlemlerinde Phantom her işlemi ayrıca onaylatır. Uygulama yalnızca Solana Devnet üzerindedir.

İlk ödeme testinden önce her Phantom hesabında Devnet SOL (işlem ücreti) ve Devnet USDC bulunmalıdır. Cüzdanı uygulamada Hesap sekmesinden bağla. Bir kişi QR'ı okutunca grup ve katılımcı paylarını seçer; ürün bazlı bölüştürmede kullanıcı kendi ürünlerini Ödemeler sekmesinde görür.

## Backend ile kullanma

Önce `../allset-backend/start.command` dosyasına çift tıklayıp API'yi açık bırak. Ardından uygulamayı emülatörde aç: hesap oluşturma/giriş, gruplar, davetli üyeler, işletme adisyonları, QR üretimi, eşit ve ürün/adet bazlı bölüştürme ve ödeme talepleri bu API ile veritabanında saklanır.

Android emülatörü Mac'teki sunucuya varsayılan olarak `http://10.0.2.2:8787` adresinden ulaşır. Fiziksel telefonda `local.properties` dosyasındaki `sdk.dir` satırını koruyup altına `allsetApiBaseUrl=http://MAC_IP_ADRESI:8787` ekle; telefon ve Mac aynı Wi-Fi'de olmalı. Bu dosya kişisel bilgisayar ayarıdır ve GitHub'a eklenmez. Sunucu kurulum adımları `../allset-backend/README.md` dosyasındadır.

Escrow için Anchor programı bir kez Solana Devnet'e derlenip deploy edilmelidir; sonra gerçek Program ID `allset-backend/.env` içindeki `ALLSET_PROGRAM_ID` alanına yazılmalıdır. Deploy adımları `../allset-chain/README.md` dosyasındadır. İşletme tarafı ödeme durumunu 15 saniyede bir yeniler. Süresi dolan eksik ödemelerde iade, katılımcının Phantom onayıyla manuel başlatılır.
