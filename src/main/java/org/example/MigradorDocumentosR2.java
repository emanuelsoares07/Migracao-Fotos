package org.example;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.io.*;
import java.net.URL;
import java.nio.file.Files;
import java.sql.*;
import java.util.UUID;
import java.net.URI;

public class MigradorDocumentosR2 {

    // Configurações do banco de dados
    private static final String DB_URL = "jdbc:postgresql://db.si9sistemas.com.br:5432/atlas";
    private static final String DB_USER = "si9_dev";
    private static final String DB_PASSWORD = "mDC2QWcvnSE3rUB8";

    // SQLs (ajuste conforme sua tabela e campos)
    private static final String SQL_SELECT = "SELECT ds_url FROM interessado_galeria WHERE ds_url  NOT LIKE'https://si9dados4.com.br/%' AND ds_url  NOT LIKE 'https://si9dados.com.br/%'";
    private static final String SQL_UPDATE = "UPDATE interessado_galeria SET ds_url = ? WHERE ds_url = ?";
    private static final String TENANT = "atlas"; // já está no seu código

    // Configurações do R2
    private static final String BUCKET_NAME = "si9dados";
    private static final String PUBLIC_URL_BASE = "https://si9dados3.com.br/"; // Ex: https://si9dados3.com.br/arquivos/
    private static final String R2_ENDPOINT = "https://cfe24f72a2a7127100b7413e9f7fd1df.r2.cloudflarestorage.com"; // Substitua pelo endpoint real
    private static final String R2_ACCESS_KEY = "a8e0b9b443fde535053e4e1dbb96d2bb";
    private static final String R2_SECRET_KEY = "66c76c4f43b0c17717e03b4b161e7bc94705d7f4e3e64a7ebc9a69ce3b813567";

    // Cliente S3
    private static final S3Client s3Client = createS3Client();

    public static void main(String[] args) {
        try (Connection conn = gerarConexao()) {
            processarMigracao(conn);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private static void processarMigracao(Connection conn) throws Exception {
        System.out.println("LOG-> Iniciando migração de documentos para " + TENANT);
        PreparedStatement ps = conn.prepareStatement(SQL_SELECT);
        ResultSet rs = ps.executeQuery();

        while (rs.next()) {
            String oldUrl = rs.getString("ds_url");

            // Tratamento da URL antiga
            if (oldUrl != null) {
                oldUrl = oldUrl.trim().replace("\t", "");
            }

            try {
                File doc = baixarArquivo(oldUrl);
                String filename = gerarNomeSeguro(oldUrl);
                String key = "documentos/" + TENANT + "/" + filename;

                String newUrl = uploadParaR2(doc, key, filename);
                atualizarBanco(conn, newUrl, oldUrl);

                System.out.println("LOG-> Documento migrado com sucesso: " + newUrl);
            } catch (Exception e) {
                System.out.println("ERR-> Falha ao migrar documento: " + oldUrl);
                System.out.println("ERR-> " + e.getMessage());
            }
        }

        rs.close();
        ps.close();
        System.out.println("LOG-> Migração finalizada.");
    }

    private static File baixarArquivo(String urlStr) throws Exception {
        URL url = new URL(urlStr);
        try (InputStream in = url.openStream()) {
            File temp = File.createTempFile(UUID.randomUUID().toString(), ".tmp");
            try (FileOutputStream fos = new FileOutputStream(temp)) {
                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = in.read(buffer)) != -1) {
                    fos.write(buffer, 0, bytesRead);
                }
            }
            return temp;
        }
    }

    private static String gerarNomeSeguro(String urlOriginal) {
        String uuid = UUID.randomUUID().toString();
        String ext = "bin";

        if (urlOriginal.contains(".")) {
            String nomeArquivo = urlOriginal.substring(urlOriginal.lastIndexOf('/') + 1);
            if (nomeArquivo.contains(".")) {
                ext = nomeArquivo.substring(nomeArquivo.lastIndexOf('.') + 1).toLowerCase();
            }
        }

        return uuid + "." + ext;
    }

    private static String uploadParaR2(File file, String key, String filename) throws Exception {
        try {
            PutObjectRequest putReq = PutObjectRequest.builder()
                    .bucket(BUCKET_NAME)
                    .key(key)
                    .contentType(Files.probeContentType(file.toPath()))
                    .build();

            s3Client.putObject(putReq, RequestBody.fromFile(file));

            return PUBLIC_URL_BASE + "documentos/" + TENANT + "/" + filename;
        } catch (S3Exception e) {
            throw new Exception("Erro ao enviar para o R2: " + e.awsErrorDetails().errorMessage());
        }
    }

    private static void atualizarBanco(Connection conn, String newUrl, String oldUrl) throws SQLException {
        PreparedStatement ps = conn.prepareStatement(SQL_UPDATE);
        ps.setString(1, newUrl);
        ps.setString(2, oldUrl);
        ps.executeUpdate();
        ps.close();
    }

    private static S3Client createS3Client() {
        return S3Client.builder()
                .endpointOverride(URI.create(R2_ENDPOINT))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(R2_ACCESS_KEY, R2_SECRET_KEY)))
                .region(Region.US_EAST_1)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    private static Connection gerarConexao() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
    }
}