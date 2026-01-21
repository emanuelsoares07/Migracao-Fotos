package org.example;


import java.awt.image.BufferedImage;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.*;
import java.util.*;

import javax.imageio.ImageIO;
import javax.net.ssl.*;

import net.coobird.thumbnailator.Thumbnails;
import net.coobird.thumbnailator.geometry.Positions;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.S3Configuration;

public class MigrarFotosR2MarcaUserAgent {

    // === CONFIGURAÇÕES DO BANCO ===
    private static final String DB_URL = "jdbc:postgresql://db.si9sistemas.com.br:5432/imobiliariadomus";
    private static final String DB_USER = "si9";
    private static final String DB_PASSWORD = "Damcrc!3051**";

    // === CONFIGURAÇÕES GERAIS ===
    private static final String SQL_SELECT = "SELECT url FROM fotos_imoveis WHERE url NOT LIKE 'https://si9dados3.com.br/%'"; // Query que busca imagens a migrar
    private static final String SQL_UPDATE = "UPDATE fotos_imoveis SET url = ? WHERE url = ?"; // Atualiza a imagem com nova URL
    private static final String SQL_SELECT_MARCA = "SELECT idconfiguracao, valor FROM configuracoes_gerais WHERE idconfiguracao IN (1, 2, 3, 6)"; // Parâmetros da marca d'água
    private static final boolean MARCADAGUA = true; // Se deve aplicar marca d'água
    private static final String TENANT = "imobiliariadomus"; // já está no seu código
//    private static final String BASE_FOLDER = "fotos"; // pasta base para as fotos

    // Cloudflare R2 Configs
    private static final String BUCKET_NAME = "si9dados";
    private static final String PUBLIC_URL_BASE = "https://si9dados3.com.br/";
    private static final String R2_ENDPOINT = "https://cfe24f72a2a7127100b7413e9f7fd1df.r2.cloudflarestorage.com"; // sem / no final
    private static final String R2_ACCESS_KEY = "a8e0b9b443fde535053e4e1dbb96d2bb";
    private static final String R2_SECRET_KEY = "66c76c4f43b0c17717e03b4b161e7bc94705d7f4e3e64a7ebc9a69ce3b813567";


    // Chaves de autenticação

    private static final S3Client s3Client = createS3Client();

    public static void main(String[] args) {
        try {
            disableSSLVerification();
            Connection conn = gerarConexao();
            processarMigracao(conn);
            conn.close();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }


    private static void processarMigracao(Connection conn) throws Exception {
        System.out.println("LOG-> Iniciando migração para tenant: " + TENANT);

        PreparedStatement statement = conn.prepareStatement(SQL_SELECT);
        ResultSet rs = statement.executeQuery();

        Map<Integer, String> params = buscarParametrosMarcaDagua(conn);
        File marcaDagua = MARCADAGUA ? loadUrl(params.get(6)) : null;

        while (rs.next()) {
            String oldUrl = rs.getString(1);
            try {
                File imagem = loadUrl(oldUrl);

                if (MARCADAGUA) {
                    imagem = adicionarMarcaDagua(imagem, marcaDagua, params);
                }

                String filename = corrigeFilename(oldUrl);
                String newUrl = uploadParaR2(imagem, filename);

                updateSistema(conn, newUrl, oldUrl);

                System.out.println("LOG-> Imagem migrada com sucesso: " + newUrl);
            } catch (Exception e) {
                System.out.println("ERR-> Falha ao migrar imagem: " + oldUrl);
                e.printStackTrace();
            }
        }

        rs.close();
        statement.close();
        System.out.println("LOG-> Processo de migração finalizado.");
    }

    private static Map<Integer, String> buscarParametrosMarcaDagua(Connection conn) throws SQLException {
        PreparedStatement ps = conn.prepareStatement(SQL_SELECT_MARCA);
        ResultSet rs = ps.executeQuery();
        Map<Integer, String> map = new HashMap<>();
        while (rs.next()) {
            map.put(rs.getInt(1), rs.getString(2));
        }
        rs.close();
        ps.close();
        return map;
    }

    private static File adicionarMarcaDagua(File imagem, File marcaDagua, Map<Integer, String> params) throws IOException {

        // 🔍 DEBUG – imprime tudo antes de processar
//        System.out.println("DEBUG imagem: " + imagem);
//        System.out.println("DEBUG existe imagem? " + (imagem != null && imagem.exists()));
//
//        System.out.println("DEBUG marcaDagua: " + marcaDagua);
//        System.out.println("DEBUG existe marcaDagua? " + (marcaDagua != null && marcaDagua.exists()));
//
//        System.out.println("DEBUG params: " + params);
//        System.out.println("DEBUG params(1): " + params.get(1));
//        System.out.println("DEBUG params(2): " + params.get(2));
//        System.out.println("DEBUG params(3): " + params.get(3));
//
//        BufferedImage test1 = ImageIO.read(imagem);
//        System.out.println("DEBUG bufferedImage: " + test1);
//
//        BufferedImage test2 = ImageIO.read(marcaDagua);
//        System.out.println("DEBUG watermarkImage: " + test2);


        int imgSize = Integer.parseInt(params.get(1));
        float imgOpacity = Float.parseFloat(params.get(3));
        Positions position = Positions.valueOf(params.get(2));

        BufferedImage bufferedImage = ImageIO.read(imagem);
        BufferedImage watermark = Thumbnails.of(ImageIO.read(marcaDagua))
                .size(bufferedImage.getWidth() / imgSize, bufferedImage.getHeight() / imgSize)
                .asBufferedImage();

        File output = File.createTempFile(UUID.randomUUID().toString(), ".jpg");
        Thumbnails.of(bufferedImage)
                .size(bufferedImage.getWidth(), bufferedImage.getHeight())
                .watermark(position, watermark, imgOpacity)
                .outputFormat("JPEG")
                .toFile(output);

        return output;
    }


    private static File loadUrl(String url) throws Exception {
        url = url.trim().replace("\t", "");

        int maxRedirects = 5;

        while (maxRedirects-- > 0) {

            URL u = new URL(url);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();

            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(false);

            int code = conn.getResponseCode();

            // --- Trata redirecionamento ---
            if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP) {
                String location = conn.getHeaderField("Location");
                if (location == null) {
                    throw new IOException("Redirecionamento sem Location: " + url);
                }

//                System.out.println("DEBUG REDIRECT: " + url + " -> " + location);

                if (!location.toLowerCase().startsWith("http")) {
                    // resolve redirect relativo
                    URL base = new URL(url);
                    location = new URL(base, location).toString();
                }

                url = location;
                continue;
            }

            if (code != 200) {
                throw new IOException("Erro HTTP ao baixar imagem: " + code + " - " + url);
            }

            String contentType = conn.getContentType();
            if (contentType == null || !contentType.startsWith("image")) {
                throw new IOException("Conteúdo não é imagem: " + contentType + " - URL final: " + url);
            }

            File temp = File.createTempFile(UUID.randomUUID().toString(), ".tmp");
            try (InputStream in = conn.getInputStream()) {
                Files.copy(in, temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            temp.deleteOnExit();
            return temp;
        }

        throw new IOException("Excesso de redirecionamentos ao baixar: " + url);
    }



    private static String corrigeFilename(String oldUrl) {
        String uniqueName = UUID.randomUUID().toString();
        if (oldUrl.contains("?")) oldUrl = oldUrl.split("\\?")[0];
        if (oldUrl.endsWith("/")) oldUrl = oldUrl.substring(0, oldUrl.length() - 1);
        String[] split = oldUrl.split("/");
        String name = split[split.length - 1].trim();
        if (name.isEmpty()) return uniqueName + ".jpg";
        if (!name.contains(".")) return uniqueName + ".jpg";
        String ext = name.substring(name.lastIndexOf('.') + 1);
        return uniqueName + "." + ext;
    }

    private static String uploadParaR2(File file, String filename) throws IOException {
        try {
            String ext = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase();
            String contentType;
            switch (ext) {
                case "jpg":
                case "jpeg":
                    contentType = "image/jpeg";
                    break;
                case "png":
                    contentType = "image/png";
                    break;
                case "webp":
                    contentType = "image/webp";
                    break;
                default:
                    contentType = "application/octet-stream";
            }
            String key = "fotos/" + TENANT + "/" + filename;
            PutObjectRequest putReq = PutObjectRequest.builder()
                    .bucket(BUCKET_NAME)
                    .key(key)
                    .contentType(contentType)
                    .build();
            s3Client.putObject(putReq, RequestBody.fromFile(file));
            return PUBLIC_URL_BASE + key;
        } catch (S3Exception e) {
            System.err.println("Erro S3:");
            System.err.println("Status Code: " + e.statusCode());
            System.err.println("Error Code: " + e.awsErrorDetails().errorCode());
            System.err.println("Message: " + e.awsErrorDetails().errorMessage());
            throw new IOException("Erro S3 ao enviar arquivo: " + e.awsErrorDetails().errorMessage(), e);
        }

    }

    private static void updateSistema(Connection conn, String newUrl, String oldUrl) throws SQLException {
        PreparedStatement stmt = conn.prepareStatement(SQL_UPDATE);
        stmt.setString(1, newUrl);
        stmt.setString(2, oldUrl);
        stmt.executeUpdate();
        stmt.close();
    }

    private static Connection gerarConexao() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
    }

    private static void disableSSLVerification() throws Exception {
        TrustManager[] trustAllCerts = new TrustManager[]{
                new X509TrustManager() {
                    public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                        return null;
                    }

                    public void checkClientTrusted(java.security.cert.X509Certificate[] certs, String authType) {
                    }

                    public void checkServerTrusted(java.security.cert.X509Certificate[] certs, String authType) {
                    }
                }
        };
        SSLContext sc = SSLContext.getInstance("SSL");
        sc.init(null, trustAllCerts, new java.security.SecureRandom());
        HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
        HttpsURLConnection.setDefaultHostnameVerifier((hostname, session) -> true);
    }


    private static S3Client createS3Client() {
        return S3Client.builder()
                .endpointOverride(URI.create(R2_ENDPOINT))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(R2_ACCESS_KEY, R2_SECRET_KEY)
                ))
                .region(Region.of("auto")) // Ou "us-east-1" se estiver funcionando
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

}