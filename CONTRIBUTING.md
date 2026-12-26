# Contribuir / Contributing

## Regras
1. **Só-leitura sempre.** Nenhum PR com escrita na ECU, apagar erros, adaptações, rotinas ou security access.
2. Só valores reais: sem leitura mostra —, estimativa etiquetada ≈. Nada simulado como leitura.
3. Candidato DID só vira leitura com **raw + foto do quadrante no mesmo momento**, repetível.
4. Sem VIN, matrícula, tokens, dados pessoais em código, logs ou issues. Log técnico da app já os redige.
5. Factos de protocolo de outras fontes citam-se com fonte/licença; não copiar código com licença incompatível.

## Reportar um DID / validação
Usa o template de issue "DID / validação" com: carro/motor/ano, adaptador, pedido e resposta raw, valor do quadrante, condições, e se repete.

## Código
- Testes verdes: `./gradlew testDebugUnitTest`
- Mudança pequena e provada melhor que o anterior; dizer o que ficou por validar em carro real.

---

## English
1. **Read-only always.** No ECU writes, code clearing, adaptations, routines or security access.
2. Real values only: no reading shows —, estimates labelled ≈.
3. A DID candidate becomes a reading only with **raw response + dashboard photo at the same moment**, repeatable.
4. No VIN, plate, tokens or personal data anywhere.
5. Cite protocol facts with source/licence; do not copy incompatibly licensed code.
Tests must pass: `./gradlew testDebugUnitTest`.
