package org.example;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

public class ExcluidorFotosR2 {

    // === CONFIGURAÇÕES CLOUDFLARE R2 ===
    private static final String BUCKET_NAME = "si9dados";
    private static final String TENANT = "atlas";
    private static final String R2_ENDPOINT = "https://cfe24f72a2a7127100b7413e9f7fd1df.r2.cloudflarestorage.com";
    private static final String R2_ACCESS_KEY = "a8e0b9b443fde535053e4e1dbb96d2bb"; // Troque essas chaves depois!
    private static final String R2_SECRET_KEY = "66c76c4f43b0c17717e03b4b161e7bc94705d7f4e3e64a7ebc9a69ce3b813567";

    public static void main(String[] args) {
        System.out.println("LOG-> Iniciando processo de exclusão no R2...");

        try (S3Client s3Client = createS3Client()) {
            apagarArquivosDoTenant(s3Client);
        } catch (Exception e) {
            System.err.println("ERR-> Ocorreu um erro durante a exclusão: " + e.getMessage());
            e.printStackTrace();
        }

        System.out.println("LOG-> Processo finalizado.");
    }

    private static void apagarArquivosDoTenant(S3Client s3Client) {
        String prefix = "fotos/" + TENANT + "/";
        String continuationToken = null;
        int totalApagados = 0;

        System.out.println("LOG-> Buscando arquivos com o prefixo: " + prefix);

        do {
            // 1. Busca os arquivos (limitado a 1000 por requisição por padrão)
            ListObjectsV2Request listReq = ListObjectsV2Request.builder()
                    .bucket(BUCKET_NAME)
                    .prefix(prefix)
                    .continuationToken(continuationToken)
                    .build();

            ListObjectsV2Response listRes = s3Client.listObjectsV2(listReq);
            List<ObjectIdentifier> objetosParaApagar = new ArrayList<>();

            for (S3Object s3Object : listRes.contents()) {
                objetosParaApagar.add(ObjectIdentifier.builder().key(s3Object.key()).build());
            }

            // 2. Apaga em lote (batch) se houver arquivos
            if (!objetosParaApagar.isEmpty()) {
                DeleteObjectsRequest deleteReq = DeleteObjectsRequest.builder()
                        .bucket(BUCKET_NAME)
                        .delete(Delete.builder().objects(objetosParaApagar).build())
                        .build();

                DeleteObjectsResponse deleteRes = s3Client.deleteObjects(deleteReq);
                totalApagados += deleteRes.deleted().size();

                System.out.println("LOG-> " + deleteRes.deleted().size() + " arquivos apagados neste lote...");
            }

            // 3. Verifica se tem mais páginas de arquivos para buscar
            continuationToken = listRes.nextContinuationToken();

        } while (continuationToken != null);

        System.out.println("LOG-> Total de arquivos apagados: " + totalApagados);
    }

    private static S3Client createS3Client() {
        return S3Client.builder()
                .endpointOverride(URI.create(R2_ENDPOINT))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(R2_ACCESS_KEY, R2_SECRET_KEY)
                ))
                .region(Region.US_EAST_1)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }
}