# DiagramIQ — Analisador Inteligente de Arquiteturas de Software

[![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk)](https://openjdk.org/)
[![Python](https://img.shields.io/badge/Python-3.11-blue?logo=python)](https://python.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-brightgreen?logo=spring)](https://spring.io/projects/spring-boot)
[![FastAPI](https://img.shields.io/badge/FastAPI-0.111-teal?logo=fastapi)](https://fastapi.tiangolo.com/)
[![AWS](https://img.shields.io/badge/AWS-LocalStack-yellow?logo=amazonaws)](https://localstack.cloud/)
[![CI/CD](https://img.shields.io/badge/CI%2FCD-GitHub%20Actions-black?logo=githubactions)](https://github.com/features/actions)

> Envie um diagrama de arquitetura (imagem ou PDF). Receba um diagnóstico estruturado de componentes, riscos e recomendações gerado por IA.

DiagramIQ é um sistema backend distribuído que combina **OCR** e **Large Language Models** para automatizar a revisão de arquiteturas de software. Em vez de análises manuais demoradas, o sistema extrai texto dos diagramas, envia para um LLM (Google Gemini) e devolve um relatório JSON com componentes identificados, pontos únicos de falha (SPOFs) e sugestões de melhoria.

---

## Sumário

- [Arquitetura e Serviços](#arquitetura-e-serviços)
- [Tecnologias e Padrões](#tecnologias-e-padrões)
- [Execução Local](#execução-local)
- [Testando o Fluxo Ponta a Ponta](#testando-o-fluxo-ponta-a-ponta)
- [Observabilidade](#observabilidade)
- [Decisões Técnicas Relevantes](#decisões-técnicas-relevantes)
- [Segurança](#segurança)
- [CI/CD e Produção](#cicd-e-produção)

---

## Arquitetura e Serviços

O sistema é um monorepo com 6 microsserviços independentes, cada um com responsabilidade única:

| Serviço | Linguagem | Porta | Responsabilidade |
|---------|-----------|-------|-----------------|
| `api-gateway` | Java / Spring Cloud | `8080` | Ponto de entrada único, rate limiting, circuit breaker |
| `upload-service` | Java / Spring Boot | `8081` | Recebe o arquivo, salva no S3, publica evento no SNS |
| `processing-service` | Python / FastAPI | `8082` | OCR via Textract (imagens) ou pytesseract (PDFs) |
| `ai-analysis-service` | Python / FastAPI | `8083` | Análise do texto extraído via Gemini LLM |
| `report-service` | Java / Spring Boot | `8084` | Persiste e expõe o relatório final de diagnóstico |
| `status-service` | Java / Spring Boot | `8085` | Rastreia e persiste o estado global do pipeline |

### Estrutura do Monorepo

```
/fase_5
├── api-gateway/          # Roteador central (Spring Cloud Gateway + Resilience4j)
├── upload-service/       # Ingestão de arquivos (S3 + Outbox Pattern)
├── processing-service/   # OCR pipeline (Textract + pytesseract fallback)
├── ai-analysis-service/  # Análise LLM (Gemini API + modo mock)
├── report-service/       # Diagnóstico final (REST + PostgreSQL)
├── status-service/       # Estado do pipeline (máquina de estados)
├── terraform/            # IaC para AWS (ECS, RDS, SNS, SQS, S3, ECR)
├── docs/                 # Documentação técnica e ADRs
├── docker-compose.yml    # Infraestrutura local (LocalStack + PostgreSQL + Redis)
├── localstack-init/      # Scripts de inicialização automática de filas/tópicos/bucket
└── init-dbs.sql          # Criação dos 3 bancos lógicos no PostgreSQL
```

---

## Tecnologias e Padrões

**Java / Spring:**
- Spring Boot 3, Spring Cloud Gateway, Spring Data JPA
- Resilience4j (circuit breaker nos fallbacks do Gateway)
- Outbox Pattern no `upload-service` (garante entrega mesmo em falha de SNS)
- Clean Architecture (Hexagonal) em todos os serviços Java

**Python:**
- FastAPI, Pydantic v2, Boto3
- Google Gemini API (`google-genai >= 1.10`)
- Deduplicação distribuída via Redis (com fallback em memória)
- Prometheus metrics expostos em `/metrics`

**Infraestrutura:**
- PostgreSQL — banco-por-serviço (`upload_db`, `report_db`, `status_db`)
- Amazon SQS + SNS — fanout de eventos entre serviços
- Amazon S3 — armazenamento de arquivos
- Amazon ECS Fargate + ALB (produção)
- LocalStack 3.8 (ambiente local)
- Terraform para IaC em produção

---

## Execução Local

### Pré-requisitos

- [Docker Desktop](https://www.docker.com/products/docker-desktop/)
- Java 21 + Maven
- Python 3.11+

### Passo 1 — Subir a infraestrutura base

Na raiz do projeto:

```bash
docker-compose up -d
```

Isso inicia:
- **LocalStack** (porta `4566`) — emula S3, SNS, SQS automaticamente via `localstack-init/init-aws.sh`
- **PostgreSQL** (porta `5432`) — cria `upload_db`, `report_db` e `status_db` via `init-dbs.sql`
- **Redis** (porta `6379`) — deduplicação distribuída dos workers Python

Aguarde até ver `LocalStack initialization completed` nos logs.

### Passo 2 — Configurar variáveis dos serviços Python

Crie os arquivos `.env` locais a partir do template:

**Windows (PowerShell):**
```powershell
Copy-Item .env.example -Destination processing-service\.env
Copy-Item .env.example -Destination ai-analysis-service\.env
```

**Linux/macOS:**
```bash
cp .env.example processing-service/.env
cp .env.example ai-analysis-service/.env
```

> O `.env.example` configura `AWS_ENDPOINT_URL=http://localhost:4566` e `MOCK_LLM=false`.
> Para rodar sem chave Gemini, edite o `.env` do `ai-analysis-service` e defina `MOCK_LLM=true`.

### Passo 3 — Iniciar os serviços Java

Em terminais separados (ou via IDE), a partir da raiz:

```bash
# Terminal 1
cd api-gateway && mvn spring-boot:run

# Terminal 2
cd upload-service && mvn spring-boot:run

# Terminal 3
cd report-service && mvn spring-boot:run

# Terminal 4
cd status-service && mvn spring-boot:run
```

### Passo 4 — Iniciar os serviços Python

```bash
# Terminal 5 — Processing Service
cd processing-service
pip install -r requirements.txt
python -m uvicorn app.main:app --reload --port 8082

# Terminal 6 — AI Analysis Service
cd ai-analysis-service
pip install -r requirements.txt
python -m uvicorn app.main:app --reload --port 8083
```

> **Windows:** use `python -m uvicorn` (o comando `uvicorn` direto pode não estar no PATH).

#### OCR local (opcional)

Para extração de texto real em imagens/PDFs sem Textract, instale os binários do sistema:

- **Ubuntu/Debian:** `sudo apt-get install tesseract-ocr poppler-utils`
- **macOS:** `brew install tesseract poppler`
- **Windows:** baixe os instaladores de [tesseract-ocr/tesseract](https://github.com/tesseract-ocr/tesseract) e [poppler for Windows](https://github.com/oschwartz10612/poppler-windows/releases)

Sem esses binários, o `processing-service` usa um placeholder que ainda permite testar o pipeline completo (especialmente com `MOCK_LLM=true`).

---

## Testando o Fluxo Ponta a Ponta

O pipeline é totalmente assíncrono. Uma chamada de upload dispara uma cadeia de eventos SQS/SNS que percorre todos os serviços de forma independente.

### 1. Upload do diagrama

```bash
curl -X POST http://localhost:8080/api/v1/upload \
  -H "Authorization: Basic YWRtaW46cGFzc3dvcmQ=" \
  -F "file=@/caminho/para/seu/diagrama.png"
```

Resposta:
```json
{ "diagramId": "f059f527-49c0-4f58-a906-a3c43b3eaaf1", "state": "Recebido" }
```

Guarde o `diagramId` — ele é o identificador de rastreamento em todo o pipeline.

### 2. Acompanhar o status

```bash
curl http://localhost:8080/api/v1/status/{diagramId} \
  -H "Authorization: Basic YWRtaW46cGFzc3dvcmQ="
```

A progressão esperada dos estados:

```
Recebido  →  Em processamento  →  Analisado
                                      └─ Erro (em caso de falha)
```

### 3. Buscar o relatório de diagnóstico

Quando o status for `Analisado`:

```bash
curl http://localhost:8080/api/v1/reports/{diagramId} \
  -H "Authorization: Basic YWRtaW46cGFzc3dvcmQ="
```

Resposta esperada:

```json
{
  "id": "7c3cefc2-...",
  "diagramId": "f059f527-...",
  "content": {
    "components": ["API Gateway", "Auth Service", "PostgreSQL"],
    "risks": [
      { "type": "SPOF", "description": "Auth Service sem réplica" }
    ],
    "recommendations": [
      "Escalar Auth Service para mínimo 2 réplicas com health check no ALB"
    ]
  },
  "generatedAt": "2026-05-17T18:42:13"
}
```

---

## Observabilidade

Todos os serviços expõem endpoints de saúde e métricas:

| Endpoint | Descrição |
|----------|-----------|
| `GET /health` | Status do serviço + estatísticas de deduplicação (Python) |
| `GET /metrics` | Métricas Prometheus em `text/plain` (Python) |
| `GET /actuator/health` | Health check Spring Boot (Java) |

**Métricas Prometheus disponíveis nos workers Python:**

```
messages_received_total     # Mensagens recebidas da fila
messages_processed_total    # Mensagens processadas com sucesso
messages_deduped_total      # Duplicatas descartadas
messages_failed_total       # Falhas de processamento
```

Consulte `docs/observability-prometheus.md` para queries PromQL e `docs/prometheus-alert-rules.yml` para regras de alerta.

---

## Decisões Técnicas Relevantes

### Outbox Pattern no Upload Service

O `upload-service` não publica diretamente no SNS após salvar o arquivo. Em vez disso, grava o evento em uma tabela `outbox_events` na mesma transação que persiste o diagrama. Um scheduler separado (`OutboxEventPublisher`) lê e publica os eventos pendentes a cada 5 segundos, com até 5 retentativas. Isso garante que **nenhum upload seja perdido silenciosamente** mesmo que o SNS esteja temporariamente indisponível.

### Deduplicação com janela temporal

Ambos os workers Python (`processing-service` e `ai-analysis-service`) implementam deduplicação baseada em `diagramId` com janela de 5 minutos. Redis é o backend preferido (persistência entre reinicializações); memória é o fallback. Isso evita re-processamento em caso de reentrega de mensagens SQS (o SQS garante *at-least-once delivery*).

### Modo Mock LLM para desenvolvimento local

A variável `MOCK_LLM=true` no `ai-analysis-service` retorna uma análise simulada sem chamar a API Gemini. Isso permite testar o pipeline completo localmente sem necessidade de chave de API ou cota disponível. O modo mock também é ativado automaticamente nos testes unitários do serviço.

### Estados do pipeline em português

Os estados do `status-service` são intencionalmente em português (`Recebido`, `Em processamento`, `Analisado`, `Erro`) para alinhar com o domínio do produto e facilitar a leitura por stakeholders não técnicos. A máquina de estados valida transições permitidas e rejeita transições retroativas.

Para detalhes sobre a decisão de banco de dados por serviço, veja:
- [`docs/adr/ADR-001-servicos-stateless-e-banco-proprio.md`](docs/adr/ADR-001-servicos-stateless-e-banco-proprio.md)
- [`docs/adr/ADR-002-pipeline-assincrono-event-driven.md`](docs/adr/ADR-002-pipeline-assincrono-event-driven.md)

---

## Segurança

### Controles implementados

- **Autenticação na borda:** OAuth2/JWT no Gateway para todas as rotas `/api/v1/**`. Modo inseguro local controlado por `ALLOW_INSECURE_LOCAL_API`.
- **Headers HTTP de proteção:** `HSTS`, `X-Frame-Options` e `X-Content-Type-Options` configurados no Gateway.
- **Validação rigorosa de uploads:** extensão permitida, tipo MIME, tamanho máximo (10 MB), proteção contra path traversal e verificação de assinatura binária (magic bytes).
- **Sanitização de entrada LLM:** caracteres de controle e delimitadores HTML são removidos antes de enviar ao Gemini. O payload é truncado a 12.000 caracteres para prevenir ataques de prompt injection por tamanho.
- **Falhas de IA não geram sucesso falso:** o pipeline propaga explicitamente o estado `Erro` em caso de falha no LLM.
- **Rede local isolada:** LocalStack, PostgreSQL e Redis expostos somente em loopback e rede `infra_internal` do Docker Compose.

### Limitações conhecidas

- Comunicação interna entre serviços em produção ainda requer definição de controles de rede (mTLS ou service mesh).
- Segredos em produção devem ser gerenciados via AWS Secrets Manager (integrado no Terraform, não nas variáveis de ambiente diretas).

---

## CI/CD e Produção

### GitHub Actions (Monorepo)

Dois workflows independentes com acionamento por caminho:

**`services-ci-cd.yml`** — acionado por mudanças em qualquer pasta de serviço:
1. Detecta quais serviços mudaram (path filtering via `dorny/paths-filter`)
2. Executa build + testes somente dos serviços alterados
3. Gera imagem Docker e publica no Amazon ECR (tag `github.sha`)
4. Força novo deployment no Amazon ECS Fargate

**`terraform-infra.yml`** — acionado por mudanças em `terraform/**`:
1. Executa `terraform fmt`, `validate`, `plan`
2. Executa `terraform apply` apenas em push para `main`

### Secrets necessários no GitHub

| Tipo | Variável |
|------|----------|
| Secret | `AWS_ROLE_ARN`, `AWS_REGION`, `DB_USERNAME`, `DB_PASSWORD`, `GEMINI_API_KEY`, `REDIS_URL`, `COGNITO_USER_POOL_ID` |
| Variable | `DEPLOY_ENV` (`dev` ou `prod`) |

Autenticação AWS via OIDC (sem chaves estáticas). Consulte `docs/github-oidc-setup.md` para configuração completa.

### Infraestrutura AWS (Terraform)

A pasta `terraform/` provisiona: VPC, ECS Fargate (6 serviços), ALB, RDS PostgreSQL (t3.micro), ElastiCache Redis, ECR (6 repositórios), SNS/SQS (filas + DLQs), S3, Amazon Cognito.

```bash
# Após configurar AWS CLI e ajustar variáveis em terraform/variables.tf:
cd terraform
terraform init
terraform apply
```
