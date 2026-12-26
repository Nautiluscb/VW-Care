package pt.sharancare.clean.domain

/**
 * Subset DTC relevante DFLA/DPF/AdBlue/EGR/turbo/injetores, PT-PT curto.
 * Conceito/schema inspirados em OpenVAG (MIT, github.com/riz4d/OpenVAG);
 * a base SQLite não está no repositório, descrições são factos DTC
 * standard traduzidos, sem base inteira nem API na app.
 */
object DtcCatalog {
    data class Info(val meaning: String, val cause: String)
    private val map = mapOf(
        "P2002" to Info("Eficiência DPF abaixo do limiar", "DPF saturado/danificado, sensor pressão dif."),
        "P2003" to Info("Eficiência DPF abaixo do limiar (banco 2)", "DPF, fugas escape"),
        "P242F" to Info("Restrição DPF — cinzas acumuladas", "DPF fim de vida, cinzas altas"),
        "P2458" to Info("Duração regeneração DPF", "Regenerações interrompidas, trajetos curtos"),
        "P2459" to Info("Frequência regeneração DPF", "Fuligem alta, injetores, EGR"),
        "P2463" to Info("Acumulação fuligem DPF", "Regeneração em falta, sensor pressão"),
        "P246C" to Info("Restrição DPF — fuligem", "DPF carregado, pós-injeção"),
        "P0470" to Info("Sensor pressão escape", "Sensor/tubos pressão diferencial"),
        "P0471" to Info("Sensor pressão escape — gama/desempenho", "Tubos entupidos, sensor"),
        "P0472" to Info("Sensor pressão escape — sinal baixo", "Cablagem, sensor"),
        "P0473" to Info("Sensor pressão escape — sinal alto", "Cablagem, sensor"),
        "P2031" to Info("Sensor temp. escape banco1 sensor2", "Sensor EGT, cablagem"),
        "P2032" to Info("Sensor temp. escape — sinal baixo", "Sensor EGT"),
        "P2033" to Info("Sensor temp. escape — sinal alto", "Sensor EGT"),
        "P242A" to Info("Sensor temp. escape banco1 sensor3", "Sensor EGT pós-DPF"),
        "P0401" to Info("Caudal EGR insuficiente", "EGR presa, condutas obstruídas"),
        "P0402" to Info("Caudal EGR excessivo", "EGR presa aberta"),
        "P0403" to Info("Circuito controlo EGR", "Atuador EGR, cablagem"),
        "P0404" to Info("Gama/desempenho controlo EGR", "EGR, sensor posição"),
        "P0405" to Info("Sensor EGR sinal baixo", "Sensor, cablagem"),
        "P0406" to Info("Sensor EGR sinal alto", "Sensor, cablagem"),
        "P046C" to Info("Sensor posição EGR — gama", "EGR carbonizada"),
        "P0299" to Info("Turbo — pressão insuficiente (underboost)", "Fugas admissão, N75, geometria presa"),
        "P0234" to Info("Turbo — pressão excessiva (overboost)", "Geometria presa, N75"),
        "P2563" to Info("Sensor posição atuador turbo", "Atuador, cablagem"),
        "P00AF" to Info("Módulo controlo turbo", "Atuador turbo"),
        "P0101" to Info("MAF — gama/desempenho", "MAF sujo, fugas admissão"),
        "P0102" to Info("MAF — sinal baixo", "MAF, cablagem"),
        "P0103" to Info("MAF — sinal alto", "MAF, cablagem"),
        "P0113" to Info("Temp. admissão — sinal alto", "Sensor IAT"),
        "P0087" to Info("Pressão rail demasiado baixa", "Bomba, filtro gasóleo, injetores retorno"),
        "P0088" to Info("Pressão rail demasiado alta", "Regulador pressão, sensor rail"),
        "P0191" to Info("Sensor pressão rail — gama", "Sensor rail, cablagem"),
        "P0201" to Info("Circuito injetor cilindro 1", "Injetor, cablagem"),
        "P0202" to Info("Circuito injetor cilindro 2", "Injetor, cablagem"),
        "P0203" to Info("Circuito injetor cilindro 3", "Injetor, cablagem"),
        "P0204" to Info("Circuito injetor cilindro 4", "Injetor, cablagem"),
        "P0263" to Info("Contribuição/equilíbrio cilindro 1", "Injetor, compressão"),
        "P0266" to Info("Contribuição/equilíbrio cilindro 2", "Injetor, compressão"),
        "P0269" to Info("Contribuição/equilíbrio cilindro 3", "Injetor, compressão"),
        "P0272" to Info("Contribuição/equilíbrio cilindro 4", "Injetor, compressão"),
        "P20E8" to Info("Pressão redutor (AdBlue) baixa", "Bomba AdBlue, fuga, cristalização"),
        "P20E9" to Info("Pressão redutor (AdBlue) alta", "Injetor AdBlue obstruído"),
        "P2047" to Info("Circuito injetor redutor", "Injetor AdBlue, cablagem"),
        "P2048" to Info("Injetor redutor — sinal baixo", "Injetor AdBlue"),
        "P2049" to Info("Injetor redutor — sinal alto", "Injetor AdBlue"),
        "P205B" to Info("Sensor temp. depósito redutor", "Sensor AdBlue"),
        "P205C" to Info("Sensor temp. redutor — sinal baixo", "Sensor AdBlue"),
        "P205D" to Info("Sensor temp. redutor — sinal alto", "Sensor AdBlue"),
        "P206A" to Info("Sensor nível redutor — gama", "Nível AdBlue, sensor"),
        "P20EE" to Info("Eficiência catalisador NOx/SCR baixa", "AdBlue qualidade/dosagem, NOx"),
        "P20EF" to Info("Eficiência SCR — dosagem", "Injetor AdBlue, bomba"),
        "P229E" to Info("Sensor NOx banco1 sensor2", "Sensor NOx"),
        "P229F" to Info("Sensor NOx — gama/desempenho", "Sensor NOx"),
        "P2200" to Info("Sensor NOx banco1 sensor1", "Sensor NOx"),
        "P2201" to Info("Sensor NOx — gama/desempenho", "Sensor NOx"),
        "P0130" to Info("Sonda lambda banco1 sensor1", "Sonda O2"),
        "P0030" to Info("Aquecedor sonda lambda", "Aquecedor O2"),
        "P2564" to Info("Sensor posição turbo — sinal baixo", "Atuador turbo"),
        "P2565" to Info("Sensor posição turbo — sinal alto", "Atuador turbo"),
        "P029A" to Info("Equilíbrio combustível cilindro 1", "Injetor"),
        "P029B" to Info("Equilíbrio combustível cilindro 2", "Injetor"),
        "P029C" to Info("Equilíbrio combustível cilindro 3", "Injetor"),
        "P029D" to Info("Equilíbrio combustível cilindro 4", "Injetor"),
    )
    fun describe(code: String): String {
        val c = code.uppercase().trim()
        val i = map[c] ?: return "$c — código sem descrição no subset DFLA"
        return "$c — ${i.meaning}. Causa provável: ${i.cause}."
    }
    fun size() = map.size
}

