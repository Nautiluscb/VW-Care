# VwCare

![VwCare](assets/vwcare-logo.webp)

> Repositório **VwCare** (arquitetura VAG). A app instalada continua **Sharan Care**; a 4.0 é package separado `pt.sharancare.v4` — ver `docs/arquitetura-vag.md`.

App Android de diagnóstico **só-leitura** para Volkswagen Sharan 7N 2.0 TDI (EA288, motor DFLA), via adaptador ELM327 Bluetooth Classic. Mostra estado do DPF, AdBlue, consumos, viagens, diagnóstico preventivo, varrimento de módulos e erros lidos — sem escrever na ECU.

> **Regra absoluta: nunca escrever na ECU, nunca apagar erros, nunca fazer adaptações.** Só leitura: Mode 01/03/07/09/0A e UDS 19/22/3E com sessões 1001/1003, allowlist no código.

## Estado
- Versão nesta pasta: **4.0** (vc1), package `pt.sharancare.v4` — módulos integrados no Diagnóstico: 19 módulos PQ46, gateway primeiro, identificação F187/F189/F19E, DTC 19 02 FF→09→08, só-leitura
- Varrimento de módulos **por validar no carro** (dois varrimentos coincidentes + DTCs contra ferramenta de referência); sem resposta não prova ausência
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
APK 4.0 + .sha256 ficam para anexar manualmente à GitHub Release (limitação das ferramentas de publicação: só texto). SHA-256: `1996e16c866aa6a4334b13c980355948a594c093c1b1307f8e521879bcd564c0`. Instalar por sideload; verificar o hash.

---

# VwCare (EN)

**Read-only** Android diagnostics for the Volkswagen Sharan 7N 2.0 TDI (EA288 DFLA) over a Bluetooth Classic ELM327. DPF, AdBlue, consumption, trips, preventive diagnostics, module scan (19 PQ46 modules, gateway-first, F187/F189/F19E identification, DTC 19 02 FF→09→08) and read-only fault codes. Module scan still to be validated on-car. Version **4.0** (vc1), package `pt.sharancare.v4`. APK to be attached manually to the GitHub Release; SHA-256 `1996e16c866aa6a4334b13c980355948a594c093c1b1307f8e521879bcd564c0`. **Never writes to the ECU, never clears codes, never adapts.** Unproven values show —; estimates are labelled ≈.

Build: JDK 17 + Android SDK 35, `./gradlew testDebugUnitTest assembleDebug`.
Help wanted: total odometer, fuel volume, direct AdBlue range and service/inspection DIDs — contribute raw logs plus a dashboard photo taken at the same moment. See `CONTRIBUTING.md`.
