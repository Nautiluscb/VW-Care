# VwCare

![VwCare](assets/vwcare-logo.webp)

> Repositório **VwCare** (arquitetura VAG). A app instalada continua **Sharan Care** (`pt.sharancare.v3`) até ordem expressa em contrário — ver `docs/arquitetura-vag.md`.

App Android de diagnóstico **só-leitura** para Volkswagen Sharan 7N 2.0 TDI (EA288, motor DFLA), via adaptador ELM327 Bluetooth Classic. Mostra estado do DPF, AdBlue, consumos, viagens, diagnóstico preventivo e erros lidos — sem escrever na ECU.

> **Regra absoluta: nunca escrever na ECU, nunca apagar erros, nunca fazer adaptações.** Só leitura: Mode 01/03/07/09/0A e UDS 19/22/3E com sessões 1001/1003, allowlist no código.

## Estado
- Versão nesta pasta: **3.0.11** (teste, vc12), package `pt.sharancare.v3`
- Validado num carro de referência (Sharan 2016 DFLA); outros carros/anos por validar
- Valores sem leitura provada mostram **—**; estimativas vão etiquetadas com ≈

## Carros suportados
- Confirmado: Sharan 7N 2.0 TDI EA288 DFLA 2016, ELM327 Bluetooth Classic (SPP)
- Provável, por validar: outros EA288 PQ (Sharan/Alhambra/Tiguan/Passat) — reporta raw+quadrante

## Compilar
Requer JDK 17 e Android SDK 35.
```bash
./gradlew testDebugUnitTest assembleDebug
```
Release assinada: cria `signing.properties` local (não versionado) com `storeFile/storePassword/keyAlias/keyPassword` e a tua keystore fora do repositório. Sem isso, release usa assinatura debug.

## Colaborar — o que falta fechar
DIDs em falta, por ordem: **odómetro total, volume de gasóleo, autonomia AdBlue direta, serviço/inspeção**.
Para cada candidato: log técnico da app (sem VIN/matrícula) + foto do quadrante no mesmo momento + condições (ralenti/carga/velocidade). Sem raw+quadrante repetível, nada é promovido a leitura. Ver `CONTRIBUTING.md` e `docs/sensores-dids.csv`.

## Documentação
- `docs/sensores-dids.csv` — tabela sensores/DIDs, escala, estado, fonte
- `docs/matriz-validacao.md` — provado / plausível / candidato / rejeitado
- `docs/arquitetura-vag.md` — camadas: transporte, perfis motor/ECU, módulos; plano de migração futura
- `LICENSE-NOTE.md` — licença por decidir pelo autor (ler antes de reutilizar)

## APK
`releases/` guarda localmente a APK 3.0.11 + .sha256 para publicação em GitHub Releases. Instalar por sideload; verificar o hash.

---

# VwCare (EN)

**Read-only** Android diagnostics for the Volkswagen Sharan 7N 2.0 TDI (EA288 DFLA) over a Bluetooth Classic ELM327. DPF, AdBlue, consumption, trips, preventive diagnostics and read-only fault codes. **Never writes to the ECU, never clears codes, never adapts.** Unproven values show —; estimates are labelled ≈.

Build: JDK 17 + Android SDK 35, `./gradlew testDebugUnitTest assembleDebug`.
Help wanted: total odometer, fuel volume, direct AdBlue range and service/inspection DIDs — contribute raw logs plus a dashboard photo taken at the same moment. See `CONTRIBUTING.md`.
