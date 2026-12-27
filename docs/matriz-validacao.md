# Matriz de validação (carro de referência DFLA 2016)

Detalhe completo em `sensores-dids.csv`.

## Provado (raw + quadrante)
- Caudal 111A raw/100 L/h — principal, validado em carga 26/12 (8,7 L/h a ~123 km/h = 7,07 vs média quadrante 7,0); MAF só fallback ≈
- Fuligem calculada 114F u16/100 g; km desde regeneração 1156 u32 m/1000
- AdBlue litros 1A6C u16/500 L (sessão 1003)
- Óleo 11BE (raw−2731)/10 °C; ambiente PID 46; autonomia gasóleo 100C raw/10 km
- RPM/velocidade/líquido Mode 01; marcha engrenada; erros lidos 03/07/0A

## Plausível / candidato forte
- Escape 11B2, pressão diferencial 14F5 raw/10 kPa, cinzas 1153/178C/1793
- Binário 1047 s16/10 Nm candidato forte (91–213 Nm em carga 26/12); AdBlue % PID 85 à parte dos litros
- Cinzas 65,4/80 g = 82% «vigiar» (não fim de vida)
- Pós-injeção 163B/167D como confirmação de regeneração (sempre 0 nos logs)

## Em falta — colaboração pedida
- Odómetro total (100E não fecha; quadrante 714 mudo; TP2.0 sem resposta no ELM atual)
- Volume/nível de gasóleo (PID 2F NO DATA; candidatos NRC)
- Autonomia AdBlue direta (29B1 não lê; estimativa litros×≈680 etiquetada)
- Serviço/inspeção/ESI do quadrante

## Rejeitado
- F45C óleo, vários DIDs NRC 31, PID 62 binário NO DATA neste carro

## 4.0 — varrimento de módulos (por validar)
- 19 módulos PQ46 Tx/Rx, presença estrita por serviço, gateway 710 installation list 0401/0405 candidata (filtro só com pares fortes, senão varrimento completo)
- Identificação F187/F189/F19E; DTC 19 02 FF→09→08 com decode J2012/FTB/status; raw completo no relatório
- Validação pendente: dois varrimentos seguidos coincidentes e DTCs contra ferramenta de referência. Apagar erros bloqueado (PIN futuro registado, não implementado)
