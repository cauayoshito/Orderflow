# Guia de estudo — OrderFlow

Resumo para revisar o projeto antes de uma entrevista. Os nomes de arquivos e classes são os do código.

## 1. Caminho de um pedido: da tela ao banco

1. **Carrinho (navegador)** — `CartContext` guarda os itens no `localStorage`.
2. **Checkout** — `app/checkout/page.tsx` chama `api.createOrder(items)` (`lib/api.ts`), que faz `POST /api/customer/orders` com o JWT no header `Authorization: Bearer ...`. O corpo leva só os itens: o dono do pedido não é escolhido pelo navegador.
3. **Segurança** — `JwtAuthenticationFilter` valida o token e o `SecurityConfig` exige o papel `CLIENTE` ou `ADMIN` em `/api/customer/**`.
4. **Controller** — `OrderController.createOrder` recebe o `OrderRequest` (validado com Bean Validation), descobre o cliente pelo usuário do token (`CurrentUser.requireCustomerId`) e delega ao serviço com esse id.
5. **Serviço** — `OrderService.createOrder` (`@Transactional`): busca o cliente e cada produto, confere o estoque, baixa o estoque, cria os `OrderItem` com o preço do momento e salva o `Order` com status `PENDING`. Se algo falhar, a transação inteira é desfeita.
6. **Banco** — o JPA/Hibernate grava nas tabelas `orders` e `order_items` e atualiza `products` (PostgreSQL; H2 nos testes).
7. **Pagamento** — `CheckoutForm` chama `POST /api/payment/create-intent`; o `PaymentService` cria um PaymentIntent no Stripe com `metadata.orderId` e devolve o `clientSecret`. O `PaymentElement` confirma o pagamento e o Stripe redireciona para `/orders/confirmation`.
8. **Webhook** — o Stripe chama `POST /api/payment/webhook`. O `PaymentController` valida a assinatura e o `StripeWebhookService` aplica `PAID` ou `PAYMENT_FAILED` ao pedido (ver seção 2).
9. **Tempo real** — depois do commit da transação, o `OrderService` publica um `OrderStatusEvent` em `/topic/orders/{id}`; o hook `useOrderStatus` (STOMP/SockJS) atualiza a tela.

## 2. Como funciona a idempotência do webhook

O Stripe entrega webhooks **pelo menos uma vez** e **sem garantia de ordem**. Por isso o mesmo evento pode chegar duas vezes, e um `payment_failed` antigo pode chegar depois do `succeeded`.

- **Assinatura primeiro.** `Webhook.constructEvent` confere o HMAC do header `Stripe-Signature` com o `STRIPE_WEBHOOK_SECRET`. Se for inválida, a resposta é 400 e nada é gravado.
- **Registro do evento com restrição única.** A tabela `processed_stripe_events` tem `UNIQUE (event_id)`. Em `StripeWebhookService.process` (uma única transação):
  1. se o `event_id` já existe, retorna `DUPLICATE` sem tocar no pedido;
  2. senão, insere o `event_id` (com `flush` imediato);
  3. aplica o status ao pedido.

  Como o registro e a mudança de status estão na mesma transação, ou os dois são gravados, ou nenhum é.
- **Corrida entre entregas iguais.** Se duas entregas do mesmo evento chegam ao mesmo tempo, as duas podem passar pelo passo 1, mas só uma consegue inserir. A outra recebe `DataIntegrityViolationException`, a transação dela é desfeita (inclusive o status) e o controller responde 200.
- **Fora de ordem.** `OrderService.applyPaymentStatus` lê o pedido com lock de linha (`SELECT ... FOR UPDATE`) e ignora a mudança se o pedido já está `PAID`, `PROCESSING`, `SHIPPED` ou `DELIVERED`. Assim um `payment_failed` atrasado não derruba um pedido pago. Um `succeeded` depois de um `failed` ainda leva o pedido para `PAID`.
- **Pedido cancelado.** Pedido `CANCELED` continua cancelado. Se chegar um `succeeded`, o dinheiro já foi capturado: o backend registra um aviso (`WARN`) de que o pagamento precisa de reembolso manual. Um `failed` não reabre o pedido.
- **Notificação depois do commit.** A mensagem de WebSocket é enviada em um `afterCommit` (`TransactionSynchronization`). Se a transação for desfeita, por exemplo na corrida entre entregas iguais, ninguém recebe um status que não foi gravado.
- **Resposta 200 para duplicatas.** Se a resposta fosse erro, o Stripe tentaria entregar de novo, sem necessidade.
- **Testes.** `StripeWebhookIdempotencyTest` assina os eventos de verdade com o segredo de teste e cobre: evento repetido, evento fora de ordem, `failed` seguido de `succeeded`, pedido cancelado (`succeeded` e `failed`), assinatura inválida e a restrição única. `OrderStatusPublishAfterCommitTest` confere que nada é publicado antes do commit nem em rollback.

## 3. Quem é o dono do pedido (autorização por objeto)

Estar autenticado não basta: é preciso conferir que o recurso pertence a quem chama. Antes, `POST /api/customer/orders` aceitava `customerId` no corpo, então um cliente logado podia criar pedidos em nome de outro. As leituras por id tinham a mesma falha. Esse tipo de falha se chama IDOR (*Insecure Direct Object Reference*) ou BOLA (*Broken Object Level Authorization*), o item 1 do OWASP API Top 10.

Como ficou:

| Endpoint | Regra |
|---|---|
| `POST /api/customer/orders` | O cliente vem do JWT (`CurrentUser`); `customerId` no corpo é ignorado (o campo nem existe mais no DTO). |
| `GET /api/customer/orders/{id}` | Busca com `findByIdAndCustomerId`; pedido de outro cliente → `404`, para não revelar que existe. `ADMIN` vê todos. |
| `GET /api/customer/orders/customer/{customerId}` | Só o próprio `customerId` (`403` caso contrário). `ADMIN` vê todos. |
| `POST /api/payment/create-intent` | Confere se o pedido é do usuário antes de chamar o Stripe (`404` caso contrário). |
| WebSocket `/topic/orders/{id}` | JWT no CONNECT; SUBSCRIBE e SEND só para pedidos do próprio cliente (ou `ADMIN`). |

Os testes em `OrderControllerIntegrationTest` e `PaymentControllerTest` simulam um cliente tentando agir por outro em cada um desses casos.

O WebSocket segue a mesma regra. O handshake em `/ws` é público, porque o navegador não consegue mandar header nele, mas o `StompAuthChannelInterceptor` exige `Authorization: Bearer <jwt>` no frame CONNECT do STOMP. Depois disso, ele só deixa um cliente assinar `/topic/orders/{id}` (SUBSCRIBE) ou pedir o status em `/app/orders/track/{id}` (SEND) se o pedido for dele; `ADMIN` acompanha qualquer pedido. Mandar direto para `/topic/**` é bloqueado, para ninguém injetar um status falso para os outros inscritos. `WebSocketJwtSecurityTest` testa isso com um cliente STOMP real.

## 4. Perguntas de entrevista

1. Por que o webhook precisa ser idempotente?
2. Por que gravar o id do evento na mesma transação da mudança de status, e não antes ou depois?
3. Só o `existsByEventId` não bastaria? Para que serve a restrição única?
4. Como você trata eventos do Stripe que chegam fora de ordem?
5. Por que responder 200 para um evento repetido?
6. Como o pedido evita vender a mesma unidade de estoque duas vezes?
7. Como o status chega à tela do cliente sem recarregar a página?
8. O que você melhoraria primeiro nesse projeto?
9. Um cliente autenticado consegue ver ou criar pedidos de outro cliente? Como você garante que não?

## 5. Respostas

1. **Idempotência.** O Stripe garante entrega "pelo menos uma vez" e reenvia quando não recebe 2xx a tempo. Sem idempotência, o mesmo evento poderia publicar notificações repetidas ou reaplicar um status que já tinha mudado.
2. **Mesma transação.** Se o id fosse gravado antes e a mudança de status falhasse, o evento ficaria marcado como processado sem ter sido aplicado, e a reentrega seria ignorada. Se fosse gravado depois e essa gravação falhasse, o evento seria aplicado de novo na reentrega. Na mesma transação, os dois ficam consistentes.
3. **Restrição única.** O `exists` é só um atalho. Duas requisições simultâneas podem ver "não existe" ao mesmo tempo; quem garante que só uma vence é a restrição `UNIQUE` no banco.
4. **Fora de ordem.** O pedido é lido com lock de linha e uma regra de negócio impede que um evento de pagamento tire o pedido de um estado já pago (`PAID` ou posterior) ou cancelado. Pagamento aprovado em pedido cancelado gera um aviso de reembolso manual. O id de cada evento também é registrado.
5. **200 para duplicata.** O evento já foi tratado com sucesso. Responder erro faria o Stripe tentar de novo várias vezes sem motivo.
6. **Estoque.** `OrderService.createOrder` roda em uma transação: confere a quantidade disponível, subtrai e salva junto com o pedido. Se faltar estoque, lança exceção e nada é gravado. (Limite conhecido: não há lock otimista no produto, então dois pedidos simultâneos ainda podem disputar a mesma unidade.)
7. **Tempo real.** WebSocket com STOMP/SockJS. O backend publica em `/topic/orders/{id}` quando o status muda (admin ou webhook) e o hook `useOrderStatus` assina o tópico mandando o JWT no CONNECT do STOMP (o servidor recusa conexão sem token e assinatura de pedido alheio), com reconexão a cada 3 s.
8. **Melhorias.** (a) Versionar o banco com Flyway em vez de `ddl-auto: update`; (b) lock otimista (`@Version`) no estoque; (c) trocar o broker em memória por um broker externo (RabbitMQ/ActiveMQ) para rodar mais de uma instância do backend.
9. **Dono do pedido.** Não. O id do cliente nunca vem do navegador: o backend pega o usuário do JWT e usa o perfil de cliente ligado a ele. As leituras filtram pelo dono no banco (`findByIdAndCustomerId`) e respondem `404` para pedido alheio, para não confirmar que ele existe. Isso é autorização por objeto (falha conhecida como IDOR/BOLA); autenticação sozinha não resolve. Há testes de integração em que um cliente tenta ler, listar e pagar pedidos de outro.
