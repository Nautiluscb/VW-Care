# VwCare — arquitetura VAG (preparação, 2026-12-26)

> Âmbito desta preparação: **só esta pasta GitHub**. A app instalada
> continua **Sharan Care**, package `pt.sharancare.v4` (4.0, módulos integrados). Sem logo VW nem «7N»
> nos layouts futuros do VwCare.

## Camadas

### 1. Transporte (adaptador)
Interface prevista: abrir/fechar, enviar comando só-leitura, ler
resposta com timeout, estado da ligação. Implementações:
- **Bluetooth Classic SPP (ELM327) — funcional e validado** no carro
  de referência (código atual em `obd/ObdManager.kt`).
- BLE, Wi-Fi (ELM327 TCP) e USB serial — **interfaces preparadas no
  desenho, sem implementação prometida nem testada**. Só entram com
  hardware real, testes de bancada e a mesma allowlist só-leitura.

### 2. Protocolo
ELM327/ISO-TP + Mode 01/03/07/09/0A + UDS 19/22/3E (sessões
1001/1003), TP2.0 só sondagem de canal. Allowlist estrita no código:
nunca escrever na ECU, apagar erros ou fazer adaptações, em nenhum
transporte/perfil.

### 3. Perfis motor/ECU
- **DFLA EA288 (Sharan 7N 2016) — perfil validado atual.** DIDs e
  escalas provados em `sensores-dids.csv` / `matriz-validacao.md`.
- Outros motores VAG (EA288 variantes, EA189, TSI…) — **apenas
  candidatos estruturais**: perfil novo nasce vazio, sem DIDs/valores
  inventados nem apresentados como suportados. Cada variável só é
  promovida com raw + quadrante repetível nesse motor.

### 4. Módulos/plataformas
Separados no código e na tabela: motor `7E0/7E8`, quadrante
`714/77E`, gateway `710/77A`, ABS `713/77D`, direção `712/77C`,
infotainment `773/7DD`, BCM `70E/778` (sondagem só-log 3.0.11).
Blacklist de sondagem é por sessão **e módulo**.

### 5. Domínio/UI
Valores reais ou `—`; estimativas etiquetadas `≈`; escala dinâmica
por ecrã (telemóvel/tablet/autorrádio); dados locais primeiro, cópia
Drive com ficheiro canónico e merge sem perda.

## Migração futura de nome/package (documentado, não feito)
Mudar package exige app separada/instalação nova e perderia a
atualização por cima. Plano quando houver ordem expressa:
1. Nova app `VwCare` com package novo, assinatura própria registada.
2. Importador de dados da Sharan Care (ficheiro Drive canónico
   `sharan-care-3-*` + exportação local), merge registo a registo,
   sem apagar a app antiga até o utilizador confirmar.
3. Período de coexistência: só uma app ligada ao ELM327 de cada vez.
4. Só depois, desinstalar a antiga é decisão do utilizador.

Até lá: nome visível, package, ficheiros Drive e dados **não mudam**.

---

## English summary
Layered VAG architecture: adapter transport (Bluetooth Classic ELM327 working; BLE/Wi-Fi/USB interfaces planned), read-only protocol allowlist, engine/ECU profiles (EA288 DFLA validated, other VAG engines candidates only) and module separation. Nothing is promoted to a reading without repeatable raw + dashboard proof.

## 4.0 (2026-12-27)
Varrimento de módulos integrado no menu Diagnóstico (`domain/ModuleScan.kt`), mesma ligação ELM sob lock exclusivo, só-leitura com allowlist (apagar `14`, escrever `2E`, rotinas `31`, security `27` e VIN bloqueados). Por validar no carro.
