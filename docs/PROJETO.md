# RegaSync — visão de ponta a ponta

Este documento explica o projeto inteiro: o problema que ele resolve, os componentes físicos e de software, como os dados circulam entre eles, como o código está organizado e como rodar, testar e publicar. Os detalhes operacionais de cada funcionalidade ficam nos documentos específicos, indicados ao longo do texto:

- [README.md](../README.md): execução local, variáveis de ambiente e deploy
- [firmware/README.md](../firmware/README.md): gravação do ESP32, comandos Serial e calibração de fluxo
- [docs/humidity-calibration.md](humidity-calibration.md): faixa do sensor de umidade enviada pelo site
- [docs/manual-irrigation.md](manual-irrigation.md): sessões de rega manual

---

## 1. O que é o RegaSync

O RegaSync é um sistema de **irrigação automatizada com monitoramento remoto**. Um ESP32 instalado no campo:

1. lê a **umidade do solo** (sensor capacitivo/resistivo no ADC);
2. conta os pulsos de um **medidor de fluxo** (vazão e volume de água);
3. liga ou desliga uma **bomba/válvula por relé**, com histerese, conforme a umidade.

O controle local funciona sozinho, mesmo sem internet. Quando há rede, o ESP32 envia as medições por **MQTT com TLS** a uma VPS. Na VPS, uma aplicação **Spring Boot** grava as leituras no **PostgreSQL** e as exibe num painel web: dashboard, gráficos, histórico da bomba, consumo de água automático e manual, calibração remota e sessões de rega manual.

### Instalação física

```
              ┌──────────────┐
  Bomba ─────▶│ Medidor de   │──┬──▶ Ramal AUTOMÁTICO (válvula/bomba no relé, GPIO 26)
              │ fluxo GPIO27 │  │
              └──────────────┘  └──▶ Ramal MANUAL (válvula aberta à mão)

  Sensor de umidade no solo ──▶ GPIO 32 (ADC 12 bits)
```

O medidor de fluxo fica **antes da bifurcação**, então mede a água dos dois ramais juntos. O sistema separa o consumo automático do manual com as **sessões de rega manual**: durante uma sessão, o relé automático fica desligado e todo o fluxo medido é atribuído ao ramal manual (seção 6.4).

---

## 2. Arquitetura geral

```mermaid
flowchart LR
    subgraph Campo
        ESP[ESP32<br/>firmware Arduino]
        U[Sensor de umidade] --> ESP
        F[Medidor de fluxo] --> ESP
        ESP --> R[Relé / bomba]
    end

    subgraph VPS["VPS (Docker Compose)"]
        NG[Nginx<br/>HTTPS 443]
        MQ[Mosquitto<br/>MQTT TLS 8883]
        APP[Spring Boot<br/>regaSync :8080]
        DB[(PostgreSQL 17)]
        CB[Certbot<br/>Let's Encrypt]
    end

    ESP <-- "MQTT TLS 8883<br/>leituras, estado, comandos" --> MQ
    MQ <-- "MQTT 1883 (rede interna)" --> APP
    APP <--> DB
    NAV[Navegador] -- HTTPS --> NG --> APP
    CB -. certificados .-> NG
    CB -. certificados .-> MQ
```

| Componente | Tecnologia | Papel |
| --- | --- | --- |
| Firmware | ESP32 + Arduino (C++), ArduinoMqttClient, ArduinoJson, FreeRTOS | Leitura dos sensores, controle do relé, telemetria e execução de comandos |
| Broker | Eclipse Mosquitto 2 | Intermediário MQTT com autenticação por usuário e ACL por tópico |
| Backend | Java 21, Spring Boot 4.1, Spring Security, Spring Data JPA, Paho MQTT | Regras de negócio, persistência, API e páginas |
| Interface | Thymeleaf + Tailwind CSS 4 + JavaScript puro | Páginas renderizadas no servidor com atualização por polling |
| Banco | PostgreSQL 17 + Flyway | Dados persistentes, migrações versionadas e agregações em SQL |
| Borda | Nginx 1.28 + Certbot | Proxy reverso HTTPS e certificados Let's Encrypt para IP público |

---

## 3. Fluxo de dados de ponta a ponta

### 3.1 Da medição até a tela

```mermaid
sequenceDiagram
    participant S as Sensores
    participant E as ESP32
    participant M as Mosquitto
    participant A as Spring Boot
    participant D as PostgreSQL
    participant B as Navegador

    loop a cada 1 s (loop principal)
        S->>E: ADC (média de 30 amostras) + pulsos (interrupção)
        E->>E: calcula umidade %, decide relé (histerese)
    end
    loop a cada intervaloPublicacaoMs (padrão 5 s)
        E->>M: /umidade/1 {id, medidoEm, adc}
        E->>M: /fluxo/1 {id, medidoEm, pulsos, intervaloMs}
    end
    E->>M: /regasync/dispositivos/esp32/estado (retido, heartbeat 10 s)
    M->>A: entrega (QoS 1)
    A->>A: MqttConsumer → SensorService.ingest
    A->>D: INSERT sensor_readings (deduplicado por sensor+id)
    loop a cada 5 s
        B->>A: GET /api/sensores/atuais?ids=...
        A->>D: última leitura por sensor
        A-->>B: JSON {valor, unidade, medidoEm, recebidoEm}
    end
```

Passo a passo:

1. **ESP32, loop principal (1 s).** Lê o ADC 30 vezes e tira a média, converte para % com a faixa seco/molhado vigente e liga o relé se a umidade estiver abaixo de `umidadeLigar` (padrão 38%). Desliga a partir de `umidadeDesligar` (padrão 45%). Os pulsos do medidor chegam por interrupção (`FALLING` no GPIO 27).
2. **ESP32, publicação.** A cada `intervaloPublicacaoMs` (padrão 5000 ms), a janela de pulsos acumulados e o ADC entram numa fila de 30 posições. Uma tarefa FreeRTOS separada (`networkTask`) cuida do Wi-Fi, NTP, TLS e MQTT e publica sem bloquear o controle. Antes do NTP sincronizar, nada é publicado, porque `medidoEm` precisa ser UTC real.
3. **Broker.** O Mosquitto autentica o ESP32 (`MQTT_ESP_USERNAME`) e só deixa ele escrever nos próprios tópicos.
4. **Backend.** `MqttConsumer` assina `/umidade/+`, `/fluxo/+`, `/regasync/dispositivos/+/estado` e `/regasync/dispositivos/+/rega-manual/estado`, e roteia cada mensagem:
   - leituras de sensor → `SensorService.ingest`;
   - estado do dispositivo → evento `DeviceFeedback` (consumido por `PumpService` e pela confirmação de calibração);
   - estado da rega manual → evento `ManualFeedback` (consumido por `ManualIrrigationService`).
5. **Ingestão.** `SensorService.ingest` localiza o sensor pelo tópico (tipo + número), descarta mensagens de sensor inativo ou inexistente, valida o JSON (`ReadingMessage`), ignora IDs repetidos e converte o valor:
   - umidade: `100 × (seco − ADC) / (seco − molhado)`, limitado entre 0 e 100;
   - vazão: `pulsos × 60000 / (intervaloMs × pulsosPorLitro)` em L/min.

   A leitura guarda o valor bruto, o valor convertido, o instante medido e o recebido (UTC) e a versão da calibração usada.
6. **Tela.** As páginas são renderizadas pelo Thymeleaf. Os valores "ao vivo" são atualizados por polling na API JSON autenticada.

### 3.2 Do site até o ESP32 (comandos)

O servidor nunca "empurra" um comando e esquece. Todo comando do backend segue o mesmo padrão de **estado desejado + confirmação**:

1. O estado desejado fica **persistido no banco** (a faixa de calibração do sensor ou a sessão de rega manual).
2. Uma tarefa `@Scheduled` publica esse estado periodicamente como mensagem **retida, QoS 1** (calibração a cada 10 s, rega manual a cada 5 s).
3. Cada comando carrega uma **versão monotonicamente crescente**. O ESP32 aplica apenas versões maiores que a última, grava na NVS (memória flash) e só então confirma.
4. O ESP32 confirma publicando seu estado. O backend confere dispositivo, tópico, número do sensor, versão e valores antes de marcar como confirmado.

Assim, quedas de rede, reinícios do ESP32 e mensagens duplicadas ou fora de ordem não deixam o sistema num estado inconsistente.

---

## 4. Contrato MQTT

Todas as mensagens são JSON, MQTT 3.1.1, QoS 1. `{dev}` é o valor de `MQTT_ESP_USERNAME` no servidor e de `MQTT_USER` no firmware (padrão `esp32`).

| Tópico | Quem publica | Retido | Conteúdo |
| --- | --- | --- | --- |
| `/umidade/{n}` | ESP32 | não | `{"id","medidoEm","adc"}` |
| `/fluxo/{n}` | ESP32 | não | `{"id","medidoEm","pulsos","intervaloMs"}` |
| `/regasync/dispositivos/{dev}/estado` | ESP32 | sim | Configuração aplicada, umidade, ADC, relé, vazão, volume, calibrações, `online`, `medidoEm`. Last Will com `online=false` |
| `/regasync/dispositivos/{dev}/config` | servidor (script) | sim | `{"versao","umidadeLigar","umidadeDesligar","regaAutomatica","intervaloPublicacaoMs"}` |
| `/regasync/dispositivos/{dev}/sensores/umidade/{n}/calibracao` | servidor | sim | `{"versao","sensorNumero","adcSeco","adcMolhado"}` |
| `/regasync/dispositivos/{dev}/rega-manual/comando` | servidor | sim | `{"sessaoId","versao","sensorNumero","acao"}` com `acao` = `pausar`, `medir_fim` ou `retomar` |
| `/regasync/dispositivos/{dev}/rega-manual/estado` | ESP32 | sim | `{"sessaoId","versao","fase","automaticoPausado","releLigado","pulsosInicio","pulsosAtuais","bootId","interrompida","medidoEm"}` |

**Identificador de leitura (`id`).** Combina usuário, contador de boots persistido na NVS, um token aleatório do boot e uma sequência, por exemplo `esp32:42:9f3c…:17`. Uma mensagem reenviada após reconexão mantém o mesmo `id`, e o banco tem `UNIQUE (sensor_id, message_id)`, então a deduplicação é garantida.

**ACL do broker** (gerada por `mosquitto/start.sh` e `start-prod.sh` na subida do container):

- **usuário servidor:** lê os sensores e os estados; escreve `config`, `calibracao` e `rega-manual/comando`;
- **usuário ESP:** escreve os sensores, o próprio `estado` e o próprio `rega-manual/estado`; lê apenas os próprios `config`, `calibracao` e `rega-manual/comando`.

O ESP32 não consegue alterar a própria configuração nem enviar comandos. Só o servidor consegue.

---

## 5. Firmware (ESP32)

Arquivos em `firmware/sketch_sep27a/`:

| Arquivo | Conteúdo |
| --- | --- |
| `sketch_sep27a.ino` | Programa principal: `setup`, `loop`, tarefa de rede, comandos Serial, publicação |
| `device_config.h` | Pinos, calibração inicial, número dos sensores |
| `secrets.h` (não versionado; modelo em `secrets.example.h`) | Wi-Fi, host da VPS, usuário/senha MQTT |
| `humidity_calibration.h` | Estrutura e validação da faixa seco/molhado |
| `flow_calibration.h` | Máquina de estados da calibração de fluxo com copo de 500 ml |
| `manual_irrigation.h` | Estruturas da sessão de rega manual persistida |
| `trusted_roots.h` | Raízes ISRG X1/X2 para validar o TLS do Let's Encrypt |

### Organização em tarefas

- **`loop()`, núcleo de controle (1 s):** aplica configurações e calibrações recebidas (após gravar na NVS), processa comandos de rega manual e Serial, lê sensores, decide o relé e enfileira telemetria. Não depende da rede.
- **`networkTask`, tarefa FreeRTOS:** Wi-Fi → NTP → TLS → MQTT, assinaturas e publicação da fila. A comunicação com o loop é feita só por filas (`xQueue…`), sem estado compartilhado.

### Prioridade de decisão do relé

O relé fica **desligado** se qualquer uma destas condições valer:

1. há sessão de rega manual ativa (`manualHold`);
2. a rega está pausada por calibração de fluxo (`irrigationPaused`, persistido);
3. `regaAutomatica=false` na configuração.

Fora desses casos, a histerese decide: liga abaixo de `umidadeLigar` e desliga a partir de `umidadeDesligar`. Durante a calibração de fluxo, o relé fica ligado de propósito até `FINALIZAR_FLUXO`, `CANCELAR_FLUXO` ou o limite de 120 s.

### Persistência na NVS

Configuração remota, faixa de umidade, fator de pulsos/litro, pausa de calibração, sessão manual em andamento e contador de boots. Após um reinício, o ESP32 volta exatamente ao estado seguro anterior. Por exemplo, se ele reiniciar no meio de uma rega manual, o relé continua desligado.

### Comandos Serial (115200 baud, Nova linha)

`STATUS_REDE`, `STATUS_UMIDADE`, `STATUS_FLUXO`, `CALIBRAR_FLUXO`, `FINALIZAR_FLUXO`, `CANCELAR_FLUXO`, `RETOMAR_REGA`, `AJUDA`. Os detalhes estão em [firmware/README.md](../firmware/README.md).

---

## 6. Backend (Spring Boot)

### 6.1 Organização do código

O código é organizado **por funcionalidade** (package-by-feature) em `src/main/java/br/com/ufersa/regasync/`. Cada módulo segue as camadas `model` → `repository` → `service` → `ui` (controllers), com `form` (validação de formulários) e `mqtt` (integração) quando necessário.

```
regasync/
├── auth/        SecurityConfig, login, provisionamento do 1º admin (BootstrapAdmin)
├── user/        Contas (ADMIN/USER), criação de usuários pelo admin
├── sensor/      Cadastro de sensores, leituras, ingestão MQTT, gráficos,
│                calibração de umidade, política de qualidade de vazão
├── pump/        Estado atual e histórico de acionamentos do relé
├── irrigation/  Sessões de rega manual + despachante MQTT
├── dashboard/   Visão geral, consumo automático × manual, modo demonstração
└── shared/      Período de relatório, datas em horário de Brasília, navegação
```

### 6.2 Principais classes

| Classe | Responsabilidade |
| --- | --- |
| `MqttConsumer` | Cliente Paho assíncrono com reconexão automática; assina os tópicos e roteia mensagens para serviços ou eventos Spring. Só existe com `MQTT_ENABLED=true` |
| `SensorService` | Busca paginada/filtrada de sensores, CRUD (admin), histórico, últimas leituras e **ingestão** das leituras MQTT |
| `ReadingMessage` | Decodifica e valida o JSON das leituras |
| `SensorChartService` | Gera os gráficos SVG no servidor a partir de médias por minuto/hora/dia calculadas no banco, separando pontos suspeitos |
| `HumidityCalibrationService` + `HumidityCalibrationDispatcher` | Publica a faixa seco/molhado desejada a cada 10 s e confirma quando o ESP32 informa a mesma versão e os mesmos valores |
| `ManualIrrigationService` + `ManualMqttDispatcher` | Máquina de estados da rega manual; publica o comando pendente a cada 5 s e processa as confirmações |
| `PumpService` | Registra mudanças de `releLigado` vindas do `/estado` (ignora repetidas, antigas e de outro dispositivo) |
| `FlowQualityPolicy` | Limites de vazão válida (padrão 0,1 a 30 L/min), editáveis pelo admin e persistidos em `flow_quality_settings` |
| `WaterConsumptionService` | Calcula o consumo automático × manual do período |
| `DashboardService` | Monta a visão geral: contagens, 6 sensores por página, gráficos, últimas leituras, último evento da bomba e consumo |
| `DemoDashboardService` | Gera dados fictícios **em memória** para demonstração (nunca grava no banco) |
| `BootstrapAdmin` | Cria o primeiro administrador a partir de variáveis de ambiente, de forma idempotente |

### 6.3 Qualidade das medições de vazão

Leituras de vazão negativas, positivas abaixo do mínimo ou acima do máximo são marcadas como **possível interferência**. Elas:

- continuam armazenadas, porque nada é apagado nem alterado;
- aparecem em laranja nos gráficos, com o motivo, sem entrar na média da curva válida;
- **não entram no consumo**, e o dashboard informa quantas leituras e sessões foram excluídas.

A regra é aplicada na consulta. Por isso, mudar os limites em `/admin/configuracoes/fluxo` reavalia todo o histórico sem reiniciar a aplicação.

### 6.4 Consumo automático × manual

O cálculo é feito em SQL (`SensorReadingRepository.flowTotals` e `ManualIrrigationRepository.consumption`):

- **Volume de cada amostra** = `pulsos / pulsosPorLitro`, gravado em `volume_liters` com a calibração vigente no momento da medição.
- **Manual** = volumes confirmados pelo ESP32 nas sessões de rega manual (contador final − inicial).
- **Automático** = volume das amostras válidas **fora** dos intervalos das sessões manuais.
- Amostras e sessões que cruzam a borda do período ou de uma sessão são **rateadas proporcionalmente ao tempo**.
- Se o manual for maior que o total medido, o dashboard sinaliza inconsistência por falta de telemetria.

O período usa dias completos no fuso `America/Sao_Paulo` (`ReportPeriod`).

### 6.5 Máquina de estados da rega manual

```mermaid
stateDiagram-v2
    [*] --> STARTING: usuário clica "Iniciar"
    STARTING --> RUNNING: ESP confirma fase "pausada"<br/>(relé desligado, contador inicial)
    STARTING --> STOPPING: usuário finaliza
    RUNNING --> STOPPING: usuário fecha a válvula e finaliza
    STOPPING --> RESUMING: ESP confirma fase "medida"<br/>(contador final congelado)
    RESUMING --> COMPLETED: ESP confirma fase "liberada"<br/>(automático restaurado)
    COMPLETED --> [*]
```

- Versões de comando da sessão N: `3N−2` (pausar), `3N−1` (medir_fim) e `3N` (retomar).
- Há só **uma sessão ativa por ESP32**, garantida por um índice único parcial no banco (`uk_manual_active_device`).
- Só quem iniciou a sessão ou um admin pode finalizar.
- A sessão **nunca retoma o automático sozinha por tempo**, porque o servidor não tem como saber se a válvula manual foi fechada.

### 6.6 Rotas HTTP

| Rota | Acesso | Função |
| --- | --- | --- |
| `GET /login`, `POST /login`, `POST /logout` | público / autenticado | Autenticação por e-mail e senha |
| `GET /` | autenticado | Página inicial com dados da conta |
| `GET /dashboard` | autenticado | Visão geral, potes de consumo, monitoramento e gráficos |
| `GET /dashboard/demo`, `/dashboard/demo/grafico/{id}` | autenticado, com `DEMO_ENABLED=true` | Demonstração com dados fictícios |
| `GET /sensores` | autenticado | Lista com busca, filtros, ordenação e paginação |
| `GET /sensores/{id}` | autenticado | Detalhe, gráfico e histórico paginado |
| `GET /sensores/{id}/grafico` | autenticado | Gráfico ampliado (minuto/hora/dia, até 4.096 intervalos) |
| `GET /sensores/{id}/rega-manual` | autenticado | Painel e histórico da rega manual |
| `POST /sensores/{id}/rega-manual/iniciar` | autenticado | Inicia a sessão |
| `POST /sensores/{id}/rega-manual/{sessao}/finalizar` | dono ou admin | Finaliza a sessão |
| `GET /bomba/historico` | autenticado | Eventos do relé, 10 por página |
| `GET /admin/sensores/novo`, `POST /admin/sensores` | admin | Cadastro de sensor |
| `GET/POST /admin/sensores/{id}/editar` | admin | Edição e calibração do sensor |
| `GET/POST /admin/configuracoes/fluxo` | admin | Limites de vazão válida |
| `GET /admin/usuarios/novo`, `POST /admin/usuarios` | admin | Criação de usuário (sempre perfil USER) |
| `GET /api/sensores/atuais?ids=` | autenticado | Últimas leituras (até 50 IDs) |
| `GET /api/sensores/{id}/calibracao` | autenticado | Status da confirmação da faixa de umidade |
| `GET /api/regas-manuais/{sensorId}` | autenticado | Estado da sessão manual, para polling |
| `GET /actuator/health/**` | público | Health check e readiness |

### 6.7 Segurança

- Spring Security com login por formulário. O e-mail é normalizado (minúsculas, sem espaços) e a senha é guardada com **BCrypt**.
- Dois perfis: `ADMIN` e `USER`. `/admin/**` exige ADMIN, e os serviços repetem a verificação com `@PreAuthorize`.
- CSRF em todos os formulários. O ID da sessão é trocado no login (proteção contra fixação de sessão). A sessão expira após 30 minutos de inatividade.
- O cookie de sessão é `HttpOnly` e `SameSite=Lax`, e vira `Secure` em produção (`SESSION_COOKIE_SECURE=true`).
- Páginas de erro não expõem mensagem, stack trace nem erros de binding.
- Não há cadastro público nem recuperação de senha. O primeiro admin vem de `BOOTSTRAP_ADMIN_*` e as demais contas são criadas por ele.
- No MQTT, usuários distintos para servidor e ESP32, ACL por tópico, TLS na internet e porta 1883 só na rede interna.

---

## 7. Banco de dados

As migrações Flyway ficam em `src/main/resources/db/migration`. O Hibernate roda com `ddl-auto=validate`, ou seja, o esquema vem só das migrações.

```mermaid
erDiagram
    user_accounts {
        bigint id PK
        varchar email UK
        varchar password_hash
        varchar role "ADMIN | USER"
    }
    sensors {
        bigint id PK
        varchar type "UMIDADE | FLUXO"
        int number "UK com type"
        bool active
        int dry_adc
        int wet_adc
        numeric pulses_per_liter
        int calibration_version
        int humidity_applied_version
    }
    sensor_readings {
        bigint id PK
        bigint sensor_id FK
        varchar message_id "UK com sensor_id"
        timestamptz measured_at
        timestamptz received_at
        bigint raw_value
        bigint interval_ms
        numeric converted_value
        numeric volume_liters
        int calibration_version
    }
    manual_irrigations {
        bigint id PK
        bigint sensor_id FK
        varchar owner_email
        varchar device_username
        varchar status
        bigint start_pulses
        bigint last_pulses
        numeric liters
        bool interrupted
    }
    pump_states {
        varchar device PK
        bool running
        timestamptz measured_at
    }
    pump_events {
        bigint id PK
        varchar device
        bool running
        bool initial_state
        timestamptz measured_at
    }
    flow_quality_settings {
        int id PK "sempre 1"
        numeric minimum_flow
        numeric maximum_flow
    }
    sensors ||--o{ sensor_readings : "tem"
    sensors ||--o{ manual_irrigations : "tem"
```

| Migração | O que faz |
| --- | --- |
| V1 | `user_accounts`, com e-mail único e normalizado e papel restrito |
| V2 | `sensors` (calibração coerente com o tipo via `CHECK`) e `sensor_readings` (deduplicação e índice por sensor/tempo) |
| V3 | `manual_irrigations`, com índice único parcial: uma sessão ativa por dispositivo |
| V4 | Confirmação da faixa de umidade aplicada pelo ESP32 |
| V5 | `pump_states` e `pump_events` |
| V6 | `volume_liters` nas leituras, com migração dos dados antigos (vazão × duração) |
| V7 | Índices para as consultas de consumo |
| V8 | `flow_quality_settings` (linha única) |

Instantes são sempre gravados em UTC (`timestamptz`). A interface converte para `dd/MM/aaaa HH:mm:ss` no horário de Brasília (`BrazilianDates`).

---

## 8. Interface web

- **Templates Thymeleaf** em `src/main/resources/templates/`, com layout comum em `fragments/layout.html` e páginas por módulo (`dashboard/`, `sensors/`, `irrigation/`, `pump/`, `users/`, `auth/`).
- **Tailwind CSS 4**: a fonte é `src/main/frontend/app.css`, compilada com `npm run build:css` para `src/main/resources/static/css/app.css`. O CSS compilado é versionado, então o JAR não depende de Node nem de CDN em execução.
- **Gráficos** são desenhados em SVG pelo próprio servidor (`SensorChartService` calcula os `path` e pontos), sem biblioteca JavaScript de gráficos.
- **JavaScript mínimo**: polling das leituras atuais (5 s), da confirmação de calibração (`static/js/sensor-calibration.js`, 5 s) e do estado da rega manual (2 s).
- Prettier e Stylelint validam templates e CSS (`npm run check:ui`).

---

## 9. Infraestrutura e deploy

### 9.1 Desenvolvimento

`compose.yaml` sobe `app`, `db` e `mosquitto`. App e banco ficam presos ao loopback (`127.0.0.1`), o que permite rodar a aplicação pelo IntelliJ apontando para `tcp://localhost:1883` e `localhost:5432`. O passo a passo está no [README.md](../README.md).

### 9.2 Produção (VPS)

`compose.prod.yaml` sobrepõe o de desenvolvimento:

- **app** sem porta publicada, cookie `Secure`, demo forçada como desligada;
- **db** sem porta publicada;
- **mosquitto** com `start-prod.sh`: TLS na **8883**, a única porta MQTT exposta;
- **nginx** nas portas 80 (desafio ACME e redirecionamento) e 443 (proxy para `app:8080`);
- **certbot** (profile `certificates`) emite certificado **para o IP público** (perfil `shortlived`), usado pelo Nginx e pelo Mosquitto.

Scripts em `scripts/`:

| Script | Função |
| --- | --- |
| `deploy-vps.sh` | Valida o `.env`, emite o certificado se necessário, gera a configuração do Nginx e sobe o stack |
| `publish-certificate.sh` | Copia o certificado para o volume do Mosquitto |
| `renew-certificates.sh` | Renova e recarrega Nginx e Mosquitto |
| `install-renewal-timer.sh` | Instala um timer systemd que tenta renovar a cada 12 h |
| `configure-esp32.sh` | Publica um `config` retido para o ESP32 (histerese, rega automática, intervalo) |

O `Dockerfile` usa três estágios: Node gera o CSS, Maven gera o JAR e a imagem final roda em JRE 21 Alpine com usuário sem privilégios.

### 9.3 Portas

| Porta | Exposição | Serviço |
| --- | --- | --- |
| 80 / 443 | Internet | Nginx (site) |
| 8883 | Internet | Mosquitto TLS (ESP32) |
| 1883 | Só rede Docker (e loopback no dev) | Mosquitto sem TLS (backend) |
| 5432 | Só rede Docker (e loopback no dev) | PostgreSQL |
| 8080 | Só rede Docker (e loopback no dev) | Spring Boot |

---

## 10. Configuração (variáveis de ambiente)

Modelo em `.env.example`. As principais:

| Variável | Uso |
| --- | --- |
| `DATABASE_URL`, `DATABASE_USERNAME`, `DATABASE_PASSWORD`, `DATABASE_NAME`, `DATABASE_PORT` | PostgreSQL |
| `BOOTSTRAP_ADMIN_ENABLED`, `BOOTSTRAP_ADMIN_NAME`, `BOOTSTRAP_ADMIN_EMAIL`, `BOOTSTRAP_ADMIN_PASSWORD` | Primeiro administrador (desligue após o primeiro acesso) |
| `MQTT_ENABLED`, `MQTT_URL`, `MQTT_USERNAME`, `MQTT_PASSWORD` | Conexão do backend ao broker |
| `MQTT_SERVER_USERNAME`, `MQTT_SERVER_PASSWORD` | Credenciais do servidor criadas no broker |
| `MQTT_ESP_USERNAME`, `MQTT_ESP_PASSWORD` | Credenciais e identificador do ESP32 (igual a `MQTT_USER` no firmware) |
| `SESSION_COOKIE_SECURE` | `true` em HTTPS |
| `DEMO_ENABLED` | Habilita a demonstração com dados fictícios (só local) |
| `FLOW_MIN_LPM`, `FLOW_MAX_LPM` | Limites padrão de vazão válida |
| `PUBLIC_IP`, `ACME_EMAIL` | Certificado e Nginx na VPS |

---

## 11. Testes

| Tipo | Onde | Como rodar |
| --- | --- | --- |
| Integração Java (Spring Boot + Testcontainers PostgreSQL) | `src/test/java/...` | `./mvnw verify` (exige Docker) |
| Unitários do firmware (C++17 no host) | `src/test/firmware/*.cpp` | `c++ -std=c++17 ... && ./binário` (ver [firmware/README.md](../firmware/README.md)) |
| Contrato do broker (auth, ACL, retained) | `src/test/scripts/mqtt-contract.sh` | `docker run ... eclipse-mosquitto:2 /check.sh` |
| Lint da interface | templates e CSS | `npm run check:ui` |

As suítes Java cobrem autenticação e sessão (`AuthFlowTests`, `LiveLoginTests`), provisionamento do admin (`BootstrapAdminTests`), sensores e ingestão (`SensorFlowTests`, `SensorDashboardTests`), calibração de umidade, rega manual, histórico da bomba, consumo de água, qualidade de vazão e o modo demonstração. Os testes usam migrações reais num PostgreSQL descartável, nunca o banco de desenvolvimento.

---

## 12. Do zero ao funcionamento: roteiro resumido

1. **VPS:** clone o repositório, preencha o `.env` (senhas fortes, `PUBLIC_IP`, `ACME_EMAIL`, admin inicial), libere as portas 80, 443 e 8883 e rode `sh scripts/deploy-vps.sh`.
2. **Primeiro acesso:** entre em `https://SEU_IP/login` com o admin. Depois defina `BOOTSTRAP_ADMIN_ENABLED=false`, apague a senha do `.env`, recrie o `app` e instale o timer de renovação.
3. **Cadastro:** em **Sensores**, cadastre `UMIDADE nº 1` (ADC seco/molhado) e `FLUXO nº 1` (pulsos/litro), com os mesmos números de `device_config.h`.
4. **Firmware:** preencha `secrets.h` (Wi-Fi, IP da VPS, porta 8883, usuário/senha do ESP) e grave pela Arduino IDE.
5. **Validação:** no Monitor Serial, `STATUS_REDE` deve mostrar MQTT conectado. No dashboard, as leituras começam a chegar e o estado da bomba aparece.
6. **Calibração:** calibre o fluxo com o copo de 500 ml (`CALIBRAR_FLUXO` / `FINALIZAR_FLUXO`) e atualize o cadastro. Ajuste a faixa de umidade no site e aguarde a mensagem **Versão N aplicada no ESP32**.
7. **Operação:** acompanhe o dashboard, use **Rega manual** quando regar pelo ramal manual e ajuste os limites de vazão se aparecerem interferências.

---

## 13. Decisões de projeto e limitações conhecidas

**Decisões**

- **Controle local primeiro:** a irrigação não depende da nuvem. Rede e servidor só observam e configuram.
- **Estado desejado + confirmação versionada** em todo comando, em vez de comandos "dispare e esqueça".
- **Dados brutos preservados:** a leitura guarda o valor bruto e a versão da calibração. Mudar a calibração ou os limites de qualidade não reescreve o histórico.
- **Agregações no banco:** médias, rateios e consumo são calculados em SQL, e a aplicação recebe só o resultado.
- **Interface renderizada no servidor:** Thymeleaf + SVG, sem framework SPA, com o mínimo de JavaScript.

**Limitações**

- A integração atual suporta **um ESP32** (`MQTT_ESP_USERNAME`), com um sensor físico de umidade e um de fluxo. Cadastrar outros números no site não cria sensores físicos.
- A fila de telemetria do ESP32 fica em RAM (30 janelas). Quedas longas de rede ou reinícios perdem amostras não enviadas.
- O estado do relé indica o **comando** da bomba, não confirma mecanicamente que ela funcionou.
- O fator de pulsos/litro calibrado no ESP32 precisa ser copiado **manualmente** para o cadastro no site.
- A configuração de histerese e rega automática é enviada por script MQTT (`configure-esp32.sh`). Ainda não há formulário web para ela.
- Não há listagem e edição de usuários nem recuperação de senha.
