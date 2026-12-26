# Relatório de limpeza para publicação (não publicar este ficheiro se não quiseres)
Base: android-310 (3.0.10), sem tocar android-311.
Removido/excluído: app/build, .gradle, .kotlin, local.properties, keystore/.private/signing.properties (nunca copiados), tools/ de sandbox com caminhos locais.
Neutralizado: nome do autor nos comentários/textos, referências ao assistente, odómetro por defeito 181029→0 e migração forçada da âncora pessoal removida, assinatura release opcional via signing.properties local não versionado.
Mantido como evidência de calibração do carro de referência: valores raw/quadrante datados nos comentários/testes e modelo de desgaste de óleo calibrado (documentado).
Varredura: sem emails, VIN real, matrícula, tokens, chaves API, IPs privados nem credenciais; só nomes de propriedades de assinatura sem valores.
APK 3.0.10 em releases/ com sha256 conferido a84c7140…af91.
Por decidir pelo autor: licença final, nome do repositório, visibilidade, conta/organização GitHub.
