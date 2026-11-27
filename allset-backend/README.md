# AllSet API ve veritabanı

Bu servis kayıtlı kullanıcıları, grupları, adisyonları, ürünleri, ürün atamalarını ve kişiye özel ödeme taleplerini kalıcı olarak saklar. Python 3 ile gelir; ayrıca paket indirmek gerekmez. Veriler `data/allset.sqlite3` dosyasında tutulur.

## Bilgisayarda başlatma

Mac'te `start.command` dosyasına çift tıkla. İlk açılışta macOS, Terminal'in açılmasını isteyebilir. Pencere açık kaldığı sürece Android emülatörü `http://10.0.2.2:8787` üzerinden servise bağlanır. Kapatmak için Terminal penceresinde `Control+C` kullan.

Android telefon emülatör yerine kullanılacaksa, `app/src/main/java/com/allset/mobile/Api.kt` içindeki `BASE_URL` değerini Mac'in yerel ağ adresiyle değiştir; telefon ve Mac aynı Wi‑Fi'da olmalı.

## Uygulama akışı

1. Hesap oluştur veya giriş yap. Şifreler salt ile PBKDF2-HMAC-SHA256 kullanılarak saklanır; oturum anahtarı uygulamada tutulur.
2. Grup oluştur, uygulamada kayıtlı arkadaşları e-posta adresleriyle ekle.
3. İşletme sekmesinden adisyon aç. Ürün adı, adet ve birim fiyat kuruş cinsinden veritabanına yazılır; adisyon QR içeriği `allset://bill/KOD` olur.
4. Grup üyelerini seçip eşit veya ürün/adet bazlı bölüştür. Sunucu toplamı tekrar hesaplar ve ödeme talepleri oluşunca payları kilitler.
5. Başka telefonun QR okuyucusu bağlantıyı açarsa AllSet, herkese açık adisyon özetini getirir.

## API

- `POST /api/auth/register`, `POST /api/auth/login`, `GET /api/me`
- `GET /api/groups`, `POST /api/groups`, `POST|DELETE /api/groups/{id}/members`
- `GET|POST /api/bills`, `GET /api/bills/{id}`, `POST /api/bills/{id}/split`
- `GET /api/payments/requests`, `GET /public/bills/{code}`, `GET /health`

Özel uç noktalar `Authorization: Bearer <token>` ister. Tutarlar tam sayı kuruş olarak gönderilir. Ödeme/transfer uç noktası özellikle sunulmamıştır: para hareketini gerçek kılmak için Phantom imza doğrulaması, Devnet USDC mint adresi ve Solana'ya deploy edilmiş escrow programı gerekir. Uygulama, bu parçalar kurulmadan kullanıcıya sahte “ödendi”, “iade edildi” ya da “işletmeye aktarıldı” durumu göstermez.

## Kalıcı veriler

Şema servis ilk açıldığında oluşturulur. Yedek almak için servisi kapatıp `data/allset.sqlite3` dosyasını kopyala. `ALLSET_DB_PATH` ile başka veritabanı dosyası seçilebilir; `ALLSET_HOST` ve `ALLSET_PORT` ile dinleme adresi ve port değiştirilebilir.

Bu yerel kurulum telefondaki uygulamayı aynı bilgisayardaki API'ye bağlar. Her yerden erişilen bir hizmet olması için servisin ve veritabanının bir sunucuya dağıtılması, Android tarafında da HTTPS adresinin ayarlanması gerekir.
