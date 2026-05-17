# ADR-002 — Comunicação assíncrona via SNS/SQS com fanout entre serviços

- **Status:** Aceita
- **Data:** 2026-05-17
- **Contexto:** Definir o mecanismo de comunicação entre os microsserviços do pipeline de análise.

---

## Contexto

O pipeline do DiagramIQ envolve 4 etapas de processamento sequencialmente dependentes:

```
Upload → OCR → Análise LLM → Relatório/Status
```

Cada etapa tem latência variável e pode falhar de forma transitória (Textract indisponível, Gemini com rate limit, banco sobrecarregado). O sistema precisa:

1. Ser tolerante a falhas em qualquer etapa sem perder o trabalho das etapas anteriores.
2. Permitir que cada serviço escale de forma independente conforme a carga.
3. Garantir que falhas parciais não deixem dados inconsistentes.
4. Permitir que múltiplos consumidores recebam o mesmo evento (ex.: `AnalysisCompletedEvent` precisa chegar ao `report-service` e ao `status-service` simultaneamente).

---

## Decisão

Usar **Amazon SNS + SQS com padrão fanout** para toda comunicação entre serviços de processamento.

- Cada serviço **publica** eventos em um **tópico SNS**.
- O SNS distribui o evento para todas as **filas SQS assinantes**.
- Cada serviço **consome** sua fila SQS independentemente.
- Todas as filas têm **Dead Letter Queue (DLQ)** com `maxReceiveCount=3`.

O `upload-service` usa o **Outbox Pattern** como camada adicional de garantia: o evento é gravado no banco antes de ser publicado no SNS, eliminando a janela de falha entre persistência e mensageria.

---

## Justificativa

### Por que assíncrono em vez de chamadas REST síncronas?

Uma arquitetura síncrona (REST encadeado) criaria acoplamento temporal direto entre serviços:
- Se o Gemini demorar 30 segundos, o upload ficaria bloqueado aguardando.
- Se o `report-service` reiniciar, chamadas em andamento seriam perdidas.
- Escalar o `processing-service` não reduziria o tempo de resposta do cliente.

Com filas SQS:
- O cliente recebe `202 Accepted` imediatamente.
- Cada serviço processa em seu próprio ritmo e pode ser escalado independentemente.
- Falhas transitórias resultam em reentrega automática (SQS retry), não em perda de dado.

### Por que SNS fanout em vez de SQS direto ponto-a-ponto?

O `AnalysisCompletedEvent` precisa ser consumido por dois serviços distintos (`report-service` e `status-service`). Com SNS fanout:
- Um único `publish` no tópico entrega o evento às duas filas SQS.
- Adicionar novos consumidores (ex.: serviço de notificação por e-mail) não requer mudança no publicador.

### Por que Outbox Pattern no Upload Service?

O risco sem Outbox: o arquivo é salvo no S3 e no banco, mas o `publish` no SNS falha. O diagrama existiria no banco sem nunca ser processado — inconsistência silenciosa. O Outbox elimina essa janela: evento e metadados são persistidos na mesma transação, e a publicação é responsabilidade do scheduler.

---

## Consequências

### Positivas

- **Isolamento de falhas:** falha em qualquer serviço não impacta os demais. O evento aguarda na fila.
- **Escalabilidade independente:** workers podem ser escalados sem coordenação com os publicadores.
- **Extensibilidade:** novos consumidores de um evento existente não exigem mudança nos publicadores.
- **Entrega garantida:** SQS garante at-least-once delivery; deduplicação nos workers lida com re-entregas.
- **Observabilidade:** DLQs isolam mensagens problemáticas e permitem inspeção sem bloquear o fluxo principal.

### Tradeoffs

- **Consistência eventual:** o cliente não tem o relatório imediatamente após o upload. Precisa fazer polling no `status-service`.
- **Complexidade de debugging:** rastrear o fluxo de uma mensagem exige correlação de logs por `diagramId` e `correlationId` em múltiplos serviços.
- **Deduplicação obrigatória:** como SQS é at-least-once, os workers precisam ser idempotentes (implementado via Redis/memória com janela de 5 minutos).

---

## Alternativas consideradas

### 1. Chamadas REST síncronas encadeadas

- **Prós:** Debugging direto, resposta imediata ao cliente.
- **Contras:** Acoplamento temporal, falha em cascata, impossibilidade de escalar partes independentes.

### 2. Apache Kafka em vez de SNS/SQS

- **Prós:** Replay de eventos, ordenação garantida por partição, maior throughput.
- **Contras:** Operação mais complexa, não integra nativamente com ECS/Lambda sem infraestrutura adicional. O volume do sistema não justifica a complexidade do Kafka.

### 3. Banco de dados compartilhado com polling (Shared DB)

- **Prós:** Simples de implementar.
- **Contras:** Viola a separação de dados entre serviços. Cria ponto único de falha e gargalo de escalabilidade.

---

## Referências

- [`docs/adr/ADR-001-servicos-stateless-e-banco-proprio.md`](ADR-001-servicos-stateless-e-banco-proprio.md) — Decisão sobre banco por serviço
- [`docs/architecture.md`](../architecture.md) — Visão geral do sistema e diagrama de infraestrutura
- [`localstack-init/init-aws.sh`](../../localstack-init/init-aws.sh) — Configuração local das filas, tópicos e DLQs
