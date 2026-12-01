# WA-NI-ULTRA

Módulo Xposed completo para **WhatsApp** e **WhatsApp Business** (via LSPosed / Vector / YukiHookAPI 1.5), **100% gratuito**, **100% traduzido em Português** e com **Bot de Figurinhas e Áudio integrado** — sem chaves de API externas, sem pareamento e sem planos pagos.

- **Telegram:** [@NickC137](https://t.me/NickC137)
- **Versão atual:** `1.7.9`

---

## Principais Novidades (v1.7.9)

### 1. Bot de Figurinhas + Motor Embutido de Figurinhas com Som Reais (`/figsom`) e Suporte a Álbuns
- **Figurinhas com Som 100% Oficiais do WhatsApp (Subprocesso Node.js + Baileys Embutido):** roda um motor isolado (`:soundbot`) com `@whiskeysockets/baileys` + empacotamento `134 › 1 › 26 › 26` + `streamingSidecar` e sincronia exata de duração áudio/animação. Envia **Figurinhas com Som reais** (imagem/vídeo animado + som embutidos numa única figurinha oficial do WhatsApp, que toca em qualquer aparelho, favorita com som e encaminha com som — inclusive no seu próprio chat `wa.me`!).
- **Suporte Completo a Álbuns do WhatsApp + 2 Botões na Barra de Reações:**
  - Os comandos **`/fig`** e **`/figsom`** agora reconhecem **Álbuns de Mídia** (4+ fotos/vídeos agrupados): basta responder ao álbum no chat, enviar o álbum com o comando na legenda ou mandar o comando logo em seguida!
  - Ao segurar o dedo em qualquer mídia única **ou dentro de um álbum aberto**, aparecem **2 botões separados** logo abaixo dos emojis de reação: **`Figurinha`** (para fotos, GIFs e vídeos sem som) e **`Fig. c/ Som`** (para vídeos com áudio embutido 🔊).
- **Alta Qualidade 512×512 Adaptativa (`q=90` / `18 FPS` / Delta `ANMF`) + Áudio Opus 64 kbps VBR:** recorte automático centralizado em `512×512` sem perda desnecessária de nitidez em vídeos leves/curtos (respeitando o teto oficial de `500 KB` do `.webp` animado e o limite independente de `256 KB` para o áudio `.opus` em alta fidelidade).
- **Conexão única por Código de 8 Dígitos direto no celular + Chave Liga/Desliga de Bateria:** gere o código de 8 dígitos direto no Painel do Bot do WA-NI-ULTRA uma única vez (sessão blindada contra reinicializações). Quando não quiser gastar bateria extra, basta desligar a chave **"Ativar Figurinhas com Som"** para encerrar totalmente o subprocesso (`0%` de bateria extra e `0 MB` de RAM), mantendo o `/fig` e `/limites` ativos via Xposed!
- **Comandos no WhatsApp com prefixo `/` (funcionam na legenda da foto/vídeo, respondendo/marcando a mídia ou mandando logo em seguida):**
  - **`/fig`** — transforma foto, GIF ou vídeo (padrão 6s, até 10s) em figurinha 512×512 com metadados EXIF personalizados (Pacote e Autor), envia na conversa e salva automaticamente nos **Favoritos**.
    - Aceita modos (`cortar` padrão, `inteiro`/`ajustar` com bordas transparentes, `esticar`, `redondo`), trecho de vídeo (`/fig 2-7` ou `/fig 5s`), cor e legenda estilo meme (`/fig redondo amarelo bom dia`).
  - **`/figsom`** — cria figurinha **com áudio** 🔊 (enviando/respondendo a um vídeo com `/figsom` para usar o som do vídeo, ou enviando foto/vídeo com `/figsom` respondendo a um áudio).
    - Aceita trecho (`/figsom 3-8`), `/figsom parada` (quadro do vídeo vira figurinha parada com até 10s de som) e `/figsom longo` (até 10s animada / 20s parada), injeta `sound-sha256` e `🔊` no EXIF e envia a nota de voz Ogg/Opus 48 kHz sincronizada.
  - **`/limites`** — informa no chat todos os limites de foto (100 KB), vídeo/GIF (6s padrão, máx 10s, 500 KB, entrada até 16 MB) e áudio (5s animada / 10s parada, Ogg/Opus 48 kHz até 256 KB).
- **Outras pessoas podem usar no seu Chat Privado (ou Grupos):** no painel do bot você pode ativar/desativar com 1 toque para que amigos enviem `/fig`, `/figsom` e `/limites` na conversa privada com você e recebam a figurinha + áudio automaticamente em segundo plano!
- **Atalho de 1 toque no WhatsApp (Opcional):** segure o dedo em qualquer foto ou vídeo na conversa e toque em **Figurinha** (pode ser ativado ou desativado no painel do Bot de Figurinhas caso prefira usar apenas comandos).
- **Painel + Mini Terminal Rolável em Tempo Real:** card direto na tela inicial do app com controle de permissões (Só Eu / Chat Privado / Grupos), opção de ocultar o botão do menu do WhatsApp, atalho `wa.me/+55...`, Criador Rápido e Mini Terminal com rolagem independente e botão Copiar.

### 2. Nova Página de Configurações do App, Backup Automático na Instalação e Assinatura Fixa
- **Assinatura permanente do APK:** todas as atualizações usam a mesma chave de assinatura, permitindo atualizar o app por cima sem precisar desinstalar.
- **Detecção automática de Backup ao instalar:** ao abrir o app pela primeira vez, ele solicita permissão de acesso aos arquivos e verifica automaticamente se existe um backup salvo no aparelho (`Documents/WA-NI-ULTRA/default_config.json`), perguntando se você deseja restaurar suas configurações na hora.
- **Novo botão de ajustes no topo** (substituindo o antigo ícone `i`): concentra todas as opções de Backup e informações do app, deixando a Home mais limpa.
- **Exportar para Celular ou WhatsApp:** escolha salvar o `.json` no aparelho ou enviar direto para o WhatsApp.
- **Importar clicando no arquivo pelo próprio WhatsApp:** basta tocar no arquivo de configuração dentro do WhatsApp para abrir o WA-NI-ULTRA com caixa de confirmação e opção **"Sempre importar automaticamente"** (ambos configuráveis em Geral).
- **Tornar configuração atual meu Padrão:** salva um arquivo padrão persistente em `Documents/WA-NI-ULTRA/default_config.json`.
- **Redefinir com confirmação dupla:** pergunta antes de redefinir e permite escolher entre **Restaurar meu padrão salvo** ou **Redefinir tudo (tudo desativado)**.

### 3. Interface Mais Limpa, Busca Automática e Listas Dropdown
- **Busca Dinâmica na Lupa:** indexa automaticamente qualquer função presente nos XMLs (sem precisar cadastrar IDs manualmente) e ignora acentos.
- **Listas Expansíveis em TODAS as abas (Dropdown na mesma página):** as abas **Geral** (*Geral, Tela Inicial, Conversa, Figurinhas, Status*), **Privacidade**, **Mídia** e **Personalização** agrupam suas opções em categorias recolhíveis que abrem na mesma tela ao tocar (pode ser desativado em *Personalização → Listas expansíveis nas abas*).
- **Visual limpo:** removido o ícone redundante do app na barra interna, removidos os dados desnecessários de hardware na Home e removidas opções que exigiam chaves de API pagas/externas.
- **Verificador de Atualizações corrigido:** verifica Releases do GitHub e, caso ainda não exista Release publicada, compara automaticamente pelo último commit da branch `master`.

---

## Demais Recursos de Destaque

- **Mostrar dispositivo do remetente:** exibe ícone indicando se a mensagem foi enviada pelo **Celular** ou **Dispositivo Conectado (PC/Web)**, com aviso ao tocar no ícone (*Geral → Conversa*).
- **Liberar prints e gravação de tela:** remove `FLAG_SECURE` em Visualização Única, fotos de perfil e conversas trancadas (*Privacidade → Conversa*).
- **Download paralelo de mídias:** acelera downloads grandes (6 MB+) em até 8 conexões simultâneas (*Mídia → Downloads*).
- **Ocultar notificações de conversas trancadas:** silencia notificações de chats trancados de forma independente (*Privacidade → Tela Inicial*).
- **Diff visual em mensagens editadas:** destaca remoções em vermelho riscado e adições em verde negrito no histórico de edições.
- **AB Props personalizadas:** sobrescreva flags internas do WhatsApp em *Geral → Geral*.

---

## Versões suportadas do WhatsApp

- **WhatsApp:** `2.26.40.xx` até **`2.26.46.xx`**
- **WhatsApp Business:** `2.26.40.xx` até **`2.26.46.xx`**
