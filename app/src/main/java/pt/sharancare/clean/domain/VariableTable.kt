package pt.sharancare.clean.domain

/**
 * Matriz de validação por variável (refatoração leitura 0.1.12).
 * Estado: VALIDADO = cruzado com referência real da Sharan de Rafael;
 * POR_VALIDAR = candidato com fonte, raw no log, etiquetado na UI;
 * ESTIMATIVA = calculado, sempre com ≈.
 */
enum class Validation { VALIDADO, POR_VALIDAR, ESTIMATIVA }

data class VariableDef(
    val id: String, val module: String, val request: String,
    val scale: String, val unit: String, val source: String,
    val validation: Validation, val reference: String,
)

object VariableTable {
    val ALL = listOf(
        VariableDef("fuligem", "7E0", "22114F", "u16/100", "g", "VAG DPF/carro (OBDb rotula mal)",
            Validation.VALIDADO, "10,85/13,67 g 14/12; 12,47 g Relay 16/12"),
        VariableDef("km_desde_regen", "7E0", "221156", "u32 m/1000", "km", "OBDb",
            Validation.VALIDADO, "84,4/229,8 km 14/12; 188 km Relay 16/12"),
        VariableDef("pos_injecao", "7E0", "22163B/22167D", "raw!=0", "-", "v-cu",
            Validation.POR_VALIDAR, "sempre 0 nos logs; regen real por confirmar"),
        VariableDef("temp_escape", "7E0", "2211B2 entrada/2210F9 saída/221044 superfície(1003)", "(raw-2731)/10 todos, por fechar", "°C", "OBDb+carro",
            Validation.POR_VALIDAR, "26/12 carga: 11B2 raw5605-5932=287-320 °C plausível em autoestrada; etiquetado por fechar"),
        VariableDef("pressao_dif", "7E0", "2214F5", "raw/10", "kPa", "OBDb+carro",
            Validation.POR_VALIDAR, "26/12 carga raw78-125=7,8-12,5 kPa plausível; 20/12 1,7 ralenti; etiquetado por fechar"),
        VariableDef("cinzas", "7E0", "221153 volume/22178C massa/221793 limite", "1153 raw/100 L; 178C raw/10 g; 1793 raw/100 g", "L/g", "carro 20/12",
            Validation.POR_VALIDAR, "26/12: 178C 65,4g/1793 80g=82% vigiar (não fim de vida); 1153 0,16L à parte; plausível por fechar"),
        VariableDef("odometro_motor", "7E0", "22108C/2210A2", "u32 km / u32/1000", "km",
            "candidatos VAG", Validation.POR_VALIDAR,
            "100E=0x01D9 em sessão não fecha 180861 km (16/12); não promover, só log"),
        VariableDef("odometro_quadrante", "714", "2222B8/222203", "u32/1000 km", "km",
            "OBDb", Validation.POR_VALIDAR, "714 NO DATA Relay 16/12; 0.1.20 default->sessão subset ESI; quadrante 180869 km 16/12"),
        VariableDef("adblue_litros", "7E0", "221A6C (sessão 1003)", "u16/500", "L",
            "OBDb", Validation.VALIDADO,
            "1A6C=0x1763=11,97 L Relay 16/12; 11,808 L 17/12 20:33; nível % direto PID85 Car Scanner 66,27% 21:08 manda sobre litros/17=69,5%"),
        VariableDef("adblue_autonomia", "7E0", "2229B1 sem leitura; vizinhos 29B0/29B2+1A6B/D/E/70 só-log 3.0.11", "estimativa ≈litros1A6C×680", "km",
            "carro 26/12", Validation.ESTIMATIVA, "11,25L×680≈7650 vs quadrante 7500 km 26/12; direta continua sem DID provado"),
        VariableDef("caudal", "7E0/7DF", "22111A principal; 015E; 0110 MAF fallback ≈", "111A raw/100 L/h; MAF*3600/(AFR por g/rev*835) ≈", "L/h",
            "OBDb+carro", Validation.VALIDADO,
            "26/12 carga 8,7 L/h a ~123 km/h=7,07 L/100 vs média quadrante 7,0; ralenti 0,72 vs 0,7"),
        VariableDef("media_consumo", "-", "viagens+abastecimentos", "L/100 km", "L/100",
            "cálculo calibrado", Validation.ESTIMATIVA,
            "quadrante 8,3/8,5 L/100 15/12"),
        VariableDef("rpm_velocidade_liquido", "7DF", "010C/010D/0105", "J1979", "-",
            "OBD standard", Validation.VALIDADO, "2273 rpm/83 °C captura 14/12"),
        VariableDef("temp_oleo", "7E0", "2211BE", "(raw-2731)/10", "°C",
            "carro Relay+quadrante", Validation.VALIDADO,
            "20/12 66,6/67,3 °C vs quadrante 67 °C odo181029; F45C NRC31 rejeitado"),
        VariableDef("gasoleo_nivel", "-", "-", "sem DID provado: —", "%/L", "carro 20/12", Validation.POR_VALIDAR,
            "1008/2206/24FC/14B4 NRC31, PID2F NO DATA, quadrante714 mudo; nível —"),
        VariableDef("gasoleo_autonomia", "7E0", "22100C", "raw/10", "km", "carro Relay+quadrante", Validation.VALIDADO,
            "20/12 raw7100=710km quadrante; NÃO é nível"),
        VariableDef("temp_exterior", "7DF", "0146", "byte-40", "°C", "J1979+quadrante", Validation.VALIDADO,
            "20/12 PID46 12 °C vs quadrante 12,0 °C; quadrante714 mudo"),
        VariableDef("binario", "7E0/7DF", "221010/221047/22155A/22437C/0162",
            "1010/1047/437C s16/10 Nm; 155A s16/32 Nm; PID62 (A-125)%; PID63 ref Nm sondagem log; %≈Nm/340 DFLA estimativa", "Nm/%",
            "OBDb/CarGeek VAG/J1979", Validation.POR_VALIDAR,
            "26/12 1047 s16/10: 91-213 Nm em carga, candidato forte por fechar; PID62 NO DATA repetido blacklist sessão"),
        VariableDef("egt_cac_nox_egr", "7DF", "0178/0177/0183/0169",
            "EGT u16/10-40; CAC u8-40; NOx u16 ppm direto; EGR %/erro J1979", "°C/ppm/%",
            "J1979 + Car Scanner Amarok EA288 17/12", Validation.POR_VALIDAR,
            "EGT 221,8/225,2/251,9/215,4; CAC 74/44; NOx 4 ppm; EGR 0/0%"),
        VariableDef("adblue_pid85", "7DF", "0185",
            "consumo u16/200 L/h; nível byteF*100/255 %", "%/L/h",
            "J1979 + Car Scanner Amarok EA288 17/12", Validation.POR_VALIDAR,
            "consumo/pedido 0,04 L/h; nível 66,27% (=169/255)"),
        VariableDef("tempo_desde_regen", "7E0", "22115E", "bytes C/D /60 min",
            "min", "candidato externo", Validation.POR_VALIDAR, "só sondagem log, não duração"),
        VariableDef("sondagem089", "7E0", "EGT-frio", "EGT raw/10-273,1", "-", "carro 20/12", Validation.POR_VALIDAR,
            "1150/1461-64/1440 NRC31 rejeitados parar sondagem; TP2.0 sem resposta; fuligem medida114E 20,80g vs calc114F 14,63g 20/12"),
        VariableDef("sondagem311", "7E0/714/70E", "vizinhos provados+F4xx+ESI/BCM só-log",
            "raw log lote lento fatiado, blacklist sessão/módulo", "-",
            "hipóteses protocolo (factos, sem código externo)", Validation.POR_VALIDAR,
            "odómetro/volume/autonomia AdBlue/serviço: nada promovido sem raw+quadrante repetível"),
        VariableDef("erros", "7DF", "03/07/0A", "DTC J2012 só leitura", "-",
            "J1979", Validation.VALIDADO, "guardados+pendentes+permanentes; nunca apagar (04 bloqueado)"),
    )
    fun byId(id: String): VariableDef? = ALL.firstOrNull { it.id == id }
}
