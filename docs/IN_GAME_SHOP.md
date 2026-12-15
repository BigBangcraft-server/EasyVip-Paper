# Compras no jogo com /easyvip

EasyVip Paper 1.6.0 para Paper 26.3 e Java 25.

## Fluxo do jogador

1. Use `/easyvip menu` para abrir o menu configurado ou `/easyvip comprar` para usar a lista do chat.
2. Escolha o produto e digite o e-mail diretamente no chat privado da compra. Confira preço, duração, servidor, jogador e documentos.
3. Trocar produto descarta a revisão. O pedido só é criado ao confirmar.
4. Aceite os documentos e escolha Pix no jogo ou o link do Mercado Pago. O pedido vence em 24 horas e aparece como cancelado se ficar sem pagamento.
5. Após aprovação e geração, receber aviso de código disponível e estado de envio do e-mail.
6. `/easyvip compras`, `/easyvip codigo <pedido>` ou `/easyvip ativar <pedido>`. Se habilitada, confirmação de resgate continua em `/easyvip confirm`.

Código pessoal de uso único, sem validade própria; VIP conta a partir da ativação. Pacotes só podem apontar para reward keys locais consumíveis. E-mail não concede acesso à conta do site. E-mail incorreto pode ser corrigido pelo suporte após comprovação; não criar outro pagamento como tentativa de recuperação.

## Pix e troca de pagamento

O menu de revisão usa `%easyvip_shop_review_pix%` e `%easyvip_shop_review_link%` para exibir os canais disponíveis. Mantenha o identificador da revisão em cada confirmação. Os comandos são `pagarpix <review_id>` e `confirmar <review_id>`. O menu de exemplo requer PlaceholderAPI, DeluxeMenus e as duas ações `dm open bb_shop_catalog` e `dm open bb_shop_review` na lista de comandos permitidos. Atualize o exemplo de revisão ao instalar sobre uma versão que só oferecia o link.

O mapa aparece apenas para o comprador. Olhe para baixo, aguarde os avisos do chat desaparecerem e escaneie com o aplicativo do banco. Agache ou troque de slot para fechar. Em Minhas compras, o jogador pode reabrir o QR vigente. O comando `trocarpagamento <attempt_id>` solicita a troca à Webstore. A próxima cobrança aguarda o encerramento confirmado da anterior. Abaixo de 30 minutos, trocar de link para Pix exige aceitar uma nova compra de 24 horas. As mensagens podem ser alteradas em `shop_messages.yml`.

## Implantação gradual

1. Fazer backup dos bancos da Store e do EasyVip e preservar as configurações atuais. Usar os patches gerados sobre a base consolidada; não substituir alterações anteriores de produção.
2. Em homologação, aplicar a migration Rails, iniciar workers das filas payments/fulfillment/mailers/default e o scheduler recorrente. Verificar Redis compartilhado privado, HTTPS e sincronização de relógio. Não usar segredos de produção em testes.
3. Use o JAR EasyVip Paper 1.6.0 neste servidor. As versões Forge, NeoForge e Fabric 1.4.0 são distribuídas pelo projeto EasyVip Modded para Minecraft 1.21.1 e Java 21.
4. Manter shop flags desligados, confirmar o fulfillment já existente e a autenticação do jogador. Na Store, o flag ENV usa o mesmo prefixo da credencial do destino. Usar as credenciais já provisionadas, sem publicá-las.
5. Liberar um SKU de homologação nas três travas: ENV por servidor, disponibilidade de produto no admin e flags local/global no plugin. Conferir preço BRL, tier/duração, actions e destino. Nunca executar ações comerciais enviadas pela web: o SKU só escolhe uma definição local revisada.
6. Fazer compra oficial com contas de teste do Mercado Pago, e-mail de teste controlado e aplicação em sandbox. Confirmar approve/pending/reject, duplicação de webhook, timeout/reinício, e-mail indisponível, resgate simultâneo e estorno. A simulação automatizada não substitui esta etapa.
7. Validar ausência de e-mail/código em logs do servidor, proxy e plugins de auditoria. O filtro protege o logger nativo Log4j; plugins que gravam comandos diretamente em arquivos precisam de regra própria. Sem filtro nativo, novas compras são bloqueadas antes de solicitar e-mail.
8. Liberar produção por SKU e destino, acompanhando incidentes, inbox, pedidos, fila e envio de e-mail. Não reiniciar servidor com jogadores sem o procedimento operacional habitual.

## Exemplo de acréscimos no webstore.toml

Mesclar ao arquivo existente. O servidor precisa de SQL e fulfillment funcional. As vendas começam desligadas. Os canais só aparecem quando liberados pelo servidor e pela Webstore.

```toml
# raiz
shop_enabled = false
shop_pix_enabled = true
shop_link_enabled = true

[products.survival-vip-estelar-30d]
shop_enabled = false
type = "vip"
tier_id = "vip_estelar"
duration = "30d"
max_uses = 1
bind_to_player = true
```

O SKU deve ser idêntico ao da Store. O tipo reward usa reward_key_id com ações existentes e consume_on_use=true. Códigos pagos utilizam prefixo de até 32 caracteres ASCII (letras, números, hífen, underscore), mais 32 caracteres hexadecimais aleatórios. Preservar o mapeamento local para compras já pagas ao retirar um item de venda.

Adicione ou edite os nomes dos comandos da loja em `plugins/EasyVip/webstore.toml`. Exemplo:

```toml
[shop_commands]
comprar = "loja"
pagina = "pagina"
email = "email"
confirmar = "confirmar"
pagarpix = "pagarpix"
pix = "pix"
fecharpix = "fecharpix"
trocarpagamento = "trocarpagamento"
compras = "compras"
codigo = "codigo"
ativar = "ativar"
voltar = "voltar"
```

O menu, a ajuda e as sugestões usam os nomes configurados. Os nomes originais continuam como aliases para links e instruções já enviados. O comando nativo `/easyvip confirm` segue confirmando o resgate da chave.

O plugin cria `plugins/EasyVip/shop_messages.yml` com os textos do chat. Pode editar avisos, botões, ajuda, prefixo, erros e status. Por exemplo, `email_sent` muda o aviso de envio e `status.expired` muda o rótulo do pedido não pago. Preserve os marcadores como `{order}` e `{status}` para exibir esses dados. Chaves ausentes usam os valores originais. Use `/easyvip reload` para aplicar.

## Menus de compra

`/easyvip menu [SKU]` abre o catálogo ou seleciona um produto pelo mesmo fluxo da loja. Após a seleção, o jogador digita o e-mail diretamente no chat. O EasyVip intercepta a mensagem antes da publicação, valida o endereço e pode executar o comando de revisão. Configure os textos `chat_email_prompt` e `chat_email_invalid` em `shop_messages.yml`. O jogador pode reabrir o catálogo para cancelar a seleção. Configure a abertura do catálogo e da revisão no `webstore.toml`. Os comandos passam pela lista permitida do EasyVip.

```toml
[shop_menus]
catalog = "dm open bb_shop_catalog %player%"
review = "dm open bb_shop_review %player%"
```

Há exemplos completos em `docs/examples/deluxemenus`. O plugin de menu pode usar `%easyvip_shop_available_<sku>%`, `%easyvip_shop_price_<sku>%`, `%easyvip_shop_duration_<sku>%` e `%easyvip_shop_xp_<sku>%` para o catálogo. A revisão oferece `review_ready`, `review_product`, `review_price`, `review_duration`, `review_server`, `review_player`, `review_email` (mascarado) e `review_id` sob o mesmo prefixo. `%easyvip_shop_command_<ação>%` devolve o comando configurado, sem a barra.

Use `documentos` para enviar os links legais ao jogador e `confirmar <review_id>` para confirmar a revisão exibida. O link de pagamento assinado pela Store é enviado no chat ao jogador. A abertura no navegador depende do clique do jogador e das configurações de links do Minecraft. Os menus não recebem o e-mail completo ou a URL do checkout como placeholders. O fluxo de chat continua disponível em `/easyvip comprar`.

## Recompensas de ativação

No `tiers.toml`, configure uma lista `activate` em `[defaults.commands]` ou em `[vips.<id>.commands]`. A lista do VIP substitui a lista padrão quando presente. Cada compra resgatada reserva uma execução dessa lista; duas compras do mesmo VIP têm entregas separadas.

```toml
[defaults]
activation_min_free_slots = 36
activation_out_of_combat = true

[defaults.commands]
activate = [
  "playerkits2:kit give %activation_kit% %player%",
  "mcmmo:addxp %player% all %mcmmo_xp%"
]
```

O exemplo usa os campos `activation_kit` e `mcmmo_xp` de cada VIP. Use apenas os comandos dos plugins instalados e confira a lista permitida em `common.toml`. Em um servidor sem mcMMO, a lista pode excluir essa linha. As duas condições de entrega são opcionais e podem ser definidas por VIP. Quando uma condição não for atendida, a entrega continua pendente e o servidor tenta novamente quando o jogador estiver conectado.

O estado `dispatched` no registro SQL confirma a execução do comando no console; os plugins de destino registram o resultado real. Se uma execução for interrompida ou ficar em revisão, confira esses registros antes de repetir um comando, para evitar conceder itens ou XP duas vezes.

## Recuperação e limites

- Polling normal de 15s, até 20 solicitações por rodada, espera crescente com jitter até 15min após falhas. Ajustar rate limit da API conforme carga real antes de aumentar lotes/servidores. Sem promessa de entrega imediata.
- Pedido expira em 24h. Timeout de preferência não gera novo POST; após 15min sem confirmação abre revisão e incidente. Operador confere o Mercado Pago por referência antes de autorizar outra cobrança.
- Recuperação recorrente de minuto retoma criação/consulta, inbox e e-mail. A fila é persistente. Compra sem Payment local pode ser encontrada na API oficial. Resposta vazia de busca é esperada para checkout não pago.
- Chave de ativação é gerada uma vez por line_item_id; complete repetido deve devolver a mesma chave. Key/fulfillment local e código pessoal têm journaling SQL, com origem por servidor.
- Código pago fica disponível no jogo só após confirmação assinada da Store. Após isso, resgate local funciona mesmo com Store indisponível. Não depende de consultar a web no momento da ativação.
- Refund/chargeback/bloqueio cria tombstone/ack persistente. Até o servidor receber esse bloqueio existe janela de resgate durante a queda. Se já usado, registrar para revisão humana; não remover inventário/XP automaticamente.
- VIP e consumo do código são uma transação local. Pacote com crash/resultado incerto fica applying/manual_review (reportado como incerto após 120s) e não é repetido automaticamente. Não apagar o diário nem reemitir uma chave para contornar esse estado; conferir efeitos e concluir manualmente.
- Pausar as flags de novas vendas não interrompe consultas/sync/resgates existentes. Reverter o JAR para versão sem o diário comercial pode remover as proteções de resgate; pausar vendas e atendimento de códigos pagos antes de qualquer rollback de binário.
- Sessão local de revisão dura 10min; contém e-mail somente em memória, apagado após envio. Diário local guarda IDs e estado, sem e-mail. Não logar corpo bruto de checkout nem código. A Store cifra as chaves recebidas.

## Verificação local

Os testes cobrem API HMAC/replay/isolamento, revisão de preços/termos, snapshots, pagamento tardio/duplicado, recuperação sem webhook, disputa por recurso oficial, modo manual versus automático, e-mail e retorno informativo. Nos plugins: fluxo HTTP assinado de compra até código pessoal, resgate e prazo atômicos, concorrência, origem do servidor, bloqueio antes da chave, incerteza e filtro real do Log4j.

Resultados finais e arquivos de instalação acompanham o pacote local da alteração. Não foram feitos deploy, cobrança real, teste oficial com comprador Mercado Pago ou teste jogável em servidor Minecraft nesta implementação.
