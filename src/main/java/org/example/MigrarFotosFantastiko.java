package org.example;



import java.io.*;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.sql.*;
import java.util.*;

import javax.net.ssl.*;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.S3Configuration;

public class MigrarFotosFantastiko {

    // === CONFIGURAÇÕES DO BANCO ===
    private static final String DB_URL = "jdbc:postgresql://db.si9sistemas.com.br:5432/minasassessoria";
    private static final String DB_USER = "si9";
    private static final String DB_PASSWORD = "Damcrc!3051**";

    // === CONFIGURAÇÕES GERAIS ===
    private static final String SQL_SELECT = "SELECT url FROM fotos_imoveis WHERE url NOT LIKE 'https://si9dados3.com.br/%'"; // Query que busca imagens a migrar
    private static final String SQL_UPDATE = "UPDATE fotos_imoveis SET url = ? WHERE url = ?"; // Atualiza a imagem com nova URL
    private static final String TENANT = "minasassessoria"; // já está no seu código

    // Cloudflare R2 Configs
    private static final String BUCKET_NAME = "si9dados";
    private static final String PUBLIC_URL_BASE = "https://si9dados3.com.br/";
    private static final String R2_ENDPOINT = "https://cfe24f72a2a7127100b7413e9f7fd1df.r2.cloudflarestorage.com"; // sem / no final
    private static final String R2_ACCESS_KEY = "a8e0b9b443fde535053e4e1dbb96d2bb";
    private static final String R2_SECRET_KEY = "66c76c4f43b0c17717e03b4b161e7bc94705d7f4e3e64a7ebc9a69ce3b813567";

//    private static final String BUCKET_NAME = "si9dados"; // Nome do bucket R2
//    private static final String ACCOUNT_ID = "cfe24f72a2a7127100b7413e9f7fd1df"; // Account ID da Cloudflare (se usar autenticação com chave de acesso)
//    private static final String API_TOKEN = "57a39fa630ec69dc9faea15dfe3faa93f6c3f92a3edcc4504679ac3d10b16720"; // Token de API com permissão PUT
//    private static final String R2_ENDPOINT = "https://cfe24f72a2a7127100b7413e9f7fd1df.r2.cloudflarestorage.com"; // URL do endpoint R2
//    private static final String PUBLIC_URL_BASE = "https://si9dados3.com.br/fotos/"; // URL pública final do arquivo

    // Chaves de autenticação

    private static final S3Client s3Client = createS3Client();

    public static void main(String[] args) {
        try {
            // Desativa verificação SSL (útil para certificados autoassinados)
            disableSSLVerification();

            // Abre conexão com o banco
            Connection conn = gerarConexao();

            // Executa processo de migração
            processarMigracao(conn);

            // Fecha conexão
            conn.close();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    // Desativa validação de certificados SSL (para evitar erros com SSL)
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

    // Processo principal da migração
    private static void processarMigracao(Connection conn) throws Exception {
        System.out.println("LOG-> Iniciando migração para tenant: " + TENANT);

        PreparedStatement statement = conn.prepareStatement(SQL_SELECT);
        ResultSet rs = statement.executeQuery();

        while (rs.next()) {
            String oldUrl = rs.getString(1);
            try {
                File imagem = loadUrl(oldUrl);
                String filename = corrigeFilename(oldUrl); // usa extensão correta com base no parâmetro "foto="

                // Faz upload para o Cloudflare R2 e obtém nova URL pública
                String newUrl = uploadParaR2(imagem, filename);

                // Atualiza URL no banco
                updateSistema(conn, newUrl, oldUrl);

                System.out.println("LOG-> Imagem migrada com sucesso: " + newUrl);
            } catch (IOException e) {
                System.out.println("ERR-> Falha no processamento da imagem: " + oldUrl);
                System.out.println("ERR-> " + e.getMessage());
            }
        }

        rs.close();
        statement.close();

        System.out.println("LOG-> Processo de migração finalizado.");
    }

    // Cria cliente S3 para conexão com Cloudflare R2
    private static S3Client createS3Client() {
        return S3Client.builder()
                .endpointOverride(URI.create(R2_ENDPOINT))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(R2_ACCESS_KEY, R2_SECRET_KEY)
                ))
                .region(Region.US_EAST_1) // Necessário, mesmo que R2 não use regiões reais
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    // Upload do arquivo para R2 via AWS SDK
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
            throw new IOException("Erro S3 ao enviar arquivo: " + e.awsErrorDetails().errorMessage());
        }
    }

    // Faz download da imagem a partir da URL e salva em arquivo temporário
    private static File loadUrl(String url) throws Exception {
        url = url.trim().replace("\t", "");
        URLConnection connection = new URL(url).openConnection();
        connection.setRequestProperty("User-Agent", "Mozilla/5.0");

        String contentType = connection.getContentType(); // ex: image/jpeg
        InputStream input = connection.getInputStream();
        byte[] bfile = input.readAllBytes();

        String ext = "jpg"; // padrão
        if (contentType != null) {
            switch (contentType) {
                case "image/jpeg":
                    ext = "jpg";
                    break;
                case "image/png":
                    ext = "png";
                    break;
                case "image/webp":
                    ext = "webp";
                    break;
                default:
                    ext = "jpg"; // fallback
            }
        }

        File temp = File.createTempFile(UUID.randomUUID().toString(), "." + ext);
        Files.write(temp.toPath(), bfile);
        temp.deleteOnExit();
        return temp;
    }

    // Gera nome do arquivo baseado na extensão real contida no parâmetro "foto="
    private static String corrigeFilename(String oldUrl) {
        String uniqueName = UUID.randomUUID().toString();

        try {
            String[] parts = oldUrl.split("\\?");
            if (parts.length > 1) {
                String query = parts[1];
                String[] params = query.split("&");
                for (String param : params) {
                    if (param.startsWith("foto=")) {
                        String nomeOriginal = param.substring(5); // remove "foto="
                        if (nomeOriginal.contains(".")) {
                            String ext = nomeOriginal.substring(nomeOriginal.lastIndexOf('.') + 1);
                            return uniqueName + "." + ext;
                        }
                    }
                }
            }
        } catch (Exception e) {
            // ignora e cai no default
        }

        return uniqueName + ".jpg";
    }

    // Atualiza URL da imagem no banco
    private static void updateSistema(Connection conn, String newUrl, String oldUrl) throws SQLException {
        PreparedStatement stmt = conn.prepareStatement(SQL_UPDATE);
        stmt.setString(1, newUrl);
        stmt.setString(2, oldUrl);
        stmt.executeUpdate();
        stmt.close();
    }

    // Abre conexão JDBC com o banco
    private static Connection gerarConexao() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
    }
}