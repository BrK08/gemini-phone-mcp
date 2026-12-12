# Gemini Phone MCP (Cloudflare Workers + Android APK)

## 1. Canlı Cloudflare MCP Sunucusu
Cloudflare ücretsiz planında yayında:
- **MCP URL:** `https://gemini-phone-mcp.growacc-market.workers.dev/mcp`
- **OAuth Discovery:** `https://gemini-phone-mcp.growacc-market.workers.dev/.well-known/oauth-authorization-server`

## 2. Otomatik APK Derleme (GitHub Actions)
GitHub OAuth kısıtlaması nedeniyle workflow dosyasını repoda tek sefer aktif etmek için:
1. Repoda **Add file → Create new file** yoluna girin.
2. Dosya adı olarak `.github/workflows/build-apk.yml` yazın.
3. `workflows-template/build-apk.yml` içeriğini yapıştırıp **Commit changes** deyin.
4. **Actions** sekmesinde `Build Gemini Phone MCP APK` otomatik başlar (~2 dk) ve **Artifacts** altında `GeminiPhoneMCP-debug-apk` (`app-debug.apk`) dosyasını oluşturur.

## 3. Telefonda ve Gemini'de Kurulum
1. Uygulamayı aç; **Erişilebilirlik**, **Diğer Uygulamaların Üstünde Göster** ve **Pil Optimizasyonu** izinlerini ver.
   - *Xiaomi (MIUI/HyperOS) / Android 13+ cihazlarda:* Erişilebilirlik anahtarı gri ise **Ayarlar > Uygulamalar > Gemini Phone MCP > Sağ üst 3 nokta > Kısıtlı ayarlara izin ver** seçeneğini açıp geri dön.
2. **Kod Oluştur** butonuna dokun (8 haneli tek kullanımlık eşleştirme kodu üretilir).
3. `https://gemini.google.com/customize/connectors` sayfasından **+ Custom** seç:
   - **MCP Server URL:** `https://gemini-phone-mcp.growacc-market.workers.dev/mcp`
   - Açılan OAuth ekranında telefonundaki 8 haneli kodu gir ve onayla.
