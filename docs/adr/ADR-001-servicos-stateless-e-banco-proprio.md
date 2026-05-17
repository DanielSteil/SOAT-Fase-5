# ADR-001 — Banco de dados por serviço: exceção para serviços de processamento stateless

- **Status:** Aceita
- **Data:** 2026-05-17
- **Contexto:** Requisito técnico solicita que cada microsserviço tenha banco de dados próprio.

---

## Contexto

O sistema possui 6 serviços com papéis bem distintos:

| Serviço | Categoria | Tem estado de domínio? |
|---------|-----------|----------------------|
| `upload-service` | Ingestão | Sim — metadados de upload, fila Outbox |
| `report-service` | Resultado | Sim — relatório final de diagnóstico |
| `status-service` | Rastreamento | Sim — estado atual do pipeline por diagrama |
| `processing-service` | Worker OCR | Não — processa e repassa, sem fonte de verdade |
| `ai-analysis-service` | Worker LLM | Não — analisa e repassa, sem fonte de verdade |
| `api-gateway` | Borda | Não — roteamento e segurança, sem domínio próprio |

O padrão database-per-service existe para garantir **isolamento de falhas** e **autonomia de deploy**. Aplicá-lo literalmente a serviços que não têm estado de domínio seria adicionar complexidade sem benefício.

---

## Decisão

Adotar a seguinte interpretação arquitetural:

1. **Serviços com estado de domínio persistente** têm banco PostgreSQL próprio (`upload_db`, `report_db`, `status_db`).
2. **Serviços de processamento stateless** (`processing-service`, `ai-analysis-service`) não necessitam de banco relacional, desde que:
   - Não sejam a fonte de verdade de nenhum dado de negócio;
   - Implementem idempotência/deduplicação (Redis ou memória);
   - Publiquem eventos de sucesso e falha para rastreabilidade;
   - Mantenham logs estruturados com `correlationId` e `diagramId`.
3. **API Gateway** não tem banco por ser componente de borda sem domínio.

---

## Justificativa

O princípio database-per-service visa **independência** entre serviços — não impor overhead operacional onde ele não agrega valor. Os workers de processamento:

- Não são consultados diretamente por outros serviços (nunca são "a fonte da verdade").
- Têm ciclo de vida totalmente controlado pela fila SQS — se falharem, a mensagem retorna à fila.
- Escalam horizontalmente sem necessidade de coordenação de estado.
- Já garantem auditoria via eventos SNS e logs estruturados.

Adicionar banco a esses workers apenas para aderência literal ao requisito aumentaria custo de operação, complexidade de schema migration e latência por overhead de persistência — sem retorno funcional.

---

## Consequências

### Positivas

- Workers de OCR e LLM escalam horizontalmente sem coordenação de estado.
- Zero overhead de migração de schema em serviços que processam eventos.
- Custo operacional menor em produção (menos instâncias RDS).
- Recuperação de falha mais simples: reiniciar o container é suficiente.

### Riscos

- Avaliações com critério estritamente literal podem interpretar como não conformidade.
- Trilha de auditoria detalhada de cada execução depende de logs/eventos, não de banco local.

---

## Mitigações

- Esta ADR documenta explicitamente a decisão e será referenciada no relatório técnico de entrega.
- O resultado de cada execução (`AnalysisCompletedEvent`) é persistido pelo `report-service`.
- O estado de cada diagrama é persistido pelo `status-service`.
- Métricas Prometheus em `/metrics` e logs estruturados garantem observabilidade de cada execução.
- A deduplicação Redis/memória garante idempotência comprovável.

---

## Alternativas consideradas

### 1. Criar banco relacional para `processing-service` e `ai-analysis-service`

- **Prós:** Aderência literal ao requisito.
- **Contras:** Adiciona schema migration, conexão de banco e overhead de persist para serviços sem estado de negócio. Viola o princípio de responsabilidade única.

### 2. Usar banco de dados não-relacional (DynamoDB/MongoDB) apenas para auditoria de execução

- **Prós:** Auditoria local detalhada por worker.
- **Contras:** Duplica responsabilidade já coberta por `status-service`, `report-service` e logs estruturados. Acrescenta dependência sem uso operacional.

---

## Referências

- [`init-dbs.sql`](../../init-dbs.sql) — criação dos 3 bancos no PostgreSQL
- [`docs/architecture.md`](../architecture.md) — visão geral do sistema
- [`docs/adr/ADR-002-pipeline-assincrono-event-driven.md`](ADR-002-pipeline-assincrono-event-driven.md) — decisão sobre comunicação assíncrona
