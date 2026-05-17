# Arquitetura do Sistema — DiagramIQ

Este documento descreve a arquitetura do DiagramIQ: um sistema de microsserviços orientado a eventos que analisa diagramas de arquitetura de software usando OCR e Inteligência Artificial. O sistema roda integralmente na AWS (ECS Fargate) e foi projetado para ser replicável localmente via LocalStack e Docker Compose.

---

## Fluxo do Pipeline

O processamento de um diagrama percorre 6 etapas distribuídas e assíncronas:

```
Cliente → API Gateway → Upload Service → [SNS/SQS] → Processing Service
                                                           → [SNS/SQS] → AI Analysis Service
                                                                              → [SNS/SQS] → Report Service
                                                                                           → Status Service
```

### Descrição passo a passo

1. **Requisição do Cliente**
   O usuário envia uma imagem (PNG, JPEG) ou PDF contendo um diagrama de arquitetura.

2. **API Gateway** *(Spring Cloud Gateway)*
   - Valida o JWT/OAuth2 na borda.
   - Roteia para o `upload-service`.
   - Aplica rate limiting via Redis e circuit breaker (Resilience4j) por rota.

3. **Upload Service** *(Spring Boot)*
   - Valida o arquivo: extensão, MIME type, tamanho (máx. 10 MB), path traversal e assinatura binária.
   - Salva o arquivo no **Amazon S3**.
   - Persiste os metadados no **RDS PostgreSQL** (`upload_db`).
   - Grava o evento `FileUploadedEvent` na tabela `outbox_events` (Outbox Pattern).
   - O `OutboxEventPublisher` publica o evento no **SNS** de forma assíncrona, com até 5 retentativas.
   - Retorna `202 Accepted` com `diagramId` imediatamente.

4. **Processing Service** *(Python / FastAPI)*
   - Consome `FileUploadedEvent` da **fila SQS**.
   - Baixa o arquivo do S3.
   - Extrai texto via OCR:
     - Imagens: **AWS Textract** (fallback para `pytesseract` local).
     - PDFs: pipeline local `pdf2image` + `pytesseract`.
   - Publica `DiagramProcessedEvent` com o texto extraído no SNS/SQS.

5. **AI Analysis Service** *(Python / FastAPI)*
   - Consome `DiagramProcessedEvent` da **fila SQS**.
   - Sanitiza o texto (remove caracteres de controle, trunca em 12 000 chars).
   - Envia para o **Google Gemini** com instrução de sistema especializada.
   - Recebe e valida o JSON estruturado (`components`, `risks`, `recommendations`).
   - Publica `AnalysisCompletedEvent` com o JSON de análise.

6. **Report Service** *(Spring Boot)*
   - Consome `AnalysisCompletedEvent`.
   - Persiste o relatório no **RDS PostgreSQL** (`report_db`).
   - Expõe `GET /api/v1/reports/{diagramId}` para consulta.

7. **Status Service** *(Spring Boot)*
   - Escuta **todos os eventos** do pipeline via fanout SNS.
   - Mantém uma máquina de estados com as seguintes transições válidas:

   ```
   Recebido → Em processamento → Analisado
                               → Erro
   ```

   - Persiste o estado atual no **RDS PostgreSQL** (`status_db`).
   - Expõe `GET /api/v1/status/{diagramId}` para polling do cliente.

---

## Diagrama da Infraestrutura AWS

```text
                                          +-------------------+
  +--------+    +-------------+           |  Amazon S3        |
  |        |    |             |    +------>  (arquivos)       |
  | Client |--->| API Gateway |--->|       +-------------------+
  |        |    | (Spring     |    |
  +--------+    |  Cloud GW)  |    |       +-------------------+
                +-------------+    +------>  Upload Service   |---> [RDS: upload_db]
                       |                   |  (Spring Boot)    |
                       |                   +---------+---------+
                       |                             |
                       |                    FileUploadedEvent
                       |                             |
                       |                   +---------v---------+
                       |                   |  SNS / SQS        |
                       |                   +---------+---------+
                       |                             |
                       |                   +---------v---------+
                       |                   | Processing Service|
                       |                   | (FastAPI + OCR)   |
                       |                   +---------+---------+
                       |                             |
                       |                   DiagramProcessedEvent
                       |                             |
                       |                   +---------v---------+
                       |                   |  SNS / SQS        |
                       |                   +---------+---------+
                       |                             |
                       |                   +---------v---------+
                       |                   | AI Analysis Svc   |
                       |                   | (FastAPI + Gemini)|
                       |                   +---------+---------+
                       |                             |
                       |                   AnalysisCompletedEvent
                       |                             |
                       |                   +---------v---------+
                       +-------------------> Report Service   |---> [RDS: report_db]
                       |                   | (Spring Boot)    |
                       |                   +------------------+
                       |
                       |                   +------------------+
                       +-------------------> Status Service  |---> [RDS: status_db]
                                           | (Spring Boot)   |
                                           +------------------+
```

---

## Estratégia de Resiliência

| Componente | Mecanismo | Comportamento em falha |
|-----------|-----------|----------------------|
| Upload → SNS | Outbox Pattern (5s polling, 5 retries) | Evento nunca é perdido silenciosamente |
| SQS Consumers | `maxReceiveCount=3` + DLQ | Mensagens problemáticas isoladas após 3 tentativas |
| API Gateway | Resilience4j circuit breaker | Retorna 503 com mensagem em português ao cliente |
| Processing/AI workers | Deduplicação por `diagramId` (5 min) | Re-entregas SQS não causam duplo processamento |
| LLM call | Retry automático em erros transitórios; Non-retryable em quota/billing | Status `Erro` propagado ao cliente sem sucesso falso |
| Redis (deduplicação) | Fallback em memória | Worker continua funcional sem Redis |

---

## Segurança e Observabilidade

### Controles de Segurança

- **Autenticação:** JWT/OAuth2 no Gateway; Cognito User Pool em produção.
- **Validação de entrada:** magic bytes, MIME sniffing, path traversal e tamanho máximo verificados antes do upload para S3.
- **Sanitização LLM:** caracteres de controle, null bytes e delimitadores HTML (`<`, `>`) removidos antes do prompt. Payload truncado a 12 000 caracteres.
- **Rede isolada:** serviços de infraestrutura (LocalStack, PostgreSQL, Redis) na rede Docker `infra_internal`, sem exposição direta.
- **Headers de proteção:** `Strict-Transport-Security`, `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`.

### Observabilidade

- **Logs estruturados** com `correlationId` e `diagramId` em todos os serviços.
- **Métricas Prometheus** em `/metrics` nos workers Python (`messages_received_total`, `messages_processed_total`, `messages_deduped_total`, `messages_failed_total`).
- **Health checks** em `/health` (Python) e `/actuator/health` (Java).
- **DLQ monitoring:** filas dead-letter para `diagram-processing` e `ai-analysis` isolam mensagens que excedem `maxReceiveCount=3`.
- Referências: `docs/observability-prometheus.md`, `docs/prometheus-alert-rules.yml`.

---

## Arquitetura de Entrega (CI/CD Monorepo)

Dois workflows independentes no GitHub Actions, acionados por mudança de caminho:

### `services-ci-cd.yml`

Detecta quais serviços sofreram alteração com `dorny/paths-filter`, evitando builds desnecessários no monorepo.

1. **Detecção de mudanças** → path filter por serviço
2. **Build + Testes** → apenas dos serviços alterados
3. **Docker build + ECR push** → tag `github.sha`
4. **ECS deploy** → força nova task definition no Fargate

### `terraform-infra.yml`

Acionado apenas por mudanças em `terraform/**`.

1. `terraform fmt` + `validate` → garantia de qualidade
2. `terraform plan` → em PRs (review antes do apply)
3. `terraform apply` → somente em push para `main`

```text
   GitHub (push/PR)
         |
         v
   Path Filter (dorny/paths-filter)
         |
   +-----+------+
   |             |
   v             v
services-ci-cd  terraform-infra
   |                  |
   v                  v
Build+Test       tf plan/apply
   |
   v
ECR push + ECS deploy
```

### Credenciais AWS

Autenticação via OIDC com `aws-actions/configure-aws-credentials` — sem chaves estáticas no repositório. Consulte `docs/github-oidc-setup.md` para configuração da role IAM e trust policy.

---

## Referências

- [`docs/adr/ADR-001-servicos-stateless-e-banco-proprio.md`](adr/ADR-001-servicos-stateless-e-banco-proprio.md) — Decisão sobre banco de dados por serviço
- [`docs/adr/ADR-002-pipeline-assincrono-event-driven.md`](adr/ADR-002-pipeline-assincrono-event-driven.md) — Decisão sobre comunicação assíncrona
- [`docs/observability-prometheus.md`](observability-prometheus.md) — Guia de métricas e SLOs
- [`docs/github-oidc-setup.md`](github-oidc-setup.md) — Configuração OIDC para deploy
