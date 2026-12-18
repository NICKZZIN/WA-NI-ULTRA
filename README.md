# WA-NI-ULTRA

Módulo Xposed completo para **WhatsApp** e **WhatsApp Business** (via LSPosed / Vector / YukiHookAPI 1.5), **100% gratuito**, **100% traduzido em Português** e com **Bot de Figurinhas e Áudio integrado** — sem chaves de API externas, sem pareamento e sem planos pagos.

- **Telegram:** [@NickC137](https://t.me/NickC137)
- **Versão atual:** `1.9.5`

---

## Principais Novidades (v1.9.5)

### 1. Bot Sob Demanda (0% Bateria em Repouso) + Sessão Blindada + Atalhos `/s` e `/ss`
- **Motor Sob Demanda com Hibernação Automática:** o Xposed vigia o chat com `0%` de gasto de bateria e **só acorda o motor Baileys no exato momento em que um comando é enviado**, voltando a hibernar automaticamente 90s após o envio (`0 MB` de RAM e `0%` de bateria parada!).
- **Conexão Blindada (À prova de reinício do celular, quedas de Wi-Fi e atualizações):** espelhamento triplo automático da sessão (`sessao` interna + `sessao_mirror` + `Documents`/`Download`), `makeCacheableSignalKeyStore`, reconexão imediata via `NetworkCallback` ao alternar Wi-Fi/4G e proteção contra desconexões falsas no boot.
- **Comandos no WhatsApp:**
  - **`/fig`** ou **`/s`** — Figurinha sem som (fotos estáticas, vídeos sem áudio, GIFs e álbuns inteiros).
  - **`/figsom`** ou **`/ss`** — **Exclusivo para vídeos com som** (animação + áudio Ogg/Opus 48 kHz embutidos na mesma figurinha oficial `🔊`).
  - **`/limites`** — exibe todos os limites de foto, vídeo e áudio.
- **Suporte Completo a Álbuns do WhatsApp + 2 Botões na Barra de Reações:**
  - Os comandos **`/fig`** e **`/figsom`** reconhecem **Álbuns de Mídia** (2, 3 e 4..100+ fotos/vídeos agrupados): basta responder ao álbum no chat ou enviar o álbum com o comando na legenda (com reações progressivas `⏳` › `2️⃣`..`🔟` › `✅`/`🔊`).
  - Ao segurar o dedo em qualquer mídia única **ou em álbuns**, aparecem **2 botões compactos** logo abaixo dos emojis de reação: **`Figurinha`** (para fotos, GIFs e vídeos sem som) e **`Fig. c/ Som`** (para vídeos com áudio embutido 🔊).
- **Qualidade Ultra HD Nível Nickzzap (`libwebp 1.5.0` Nativo C/NEON + Limite Real `1 MB` + até `60s` @ `30 FPS`):**
  - Motor nativo `WebPAnimEncoder` (`libwebp 1.5.0`) com busca binária em 22 níveis monotônicos (até **30 FPS em 512×512**), filtro espacial-temporal 3D estilo `hqdn3d` (zera ruído de câmera no fundo para gastar todo o bitrate no movimento) e orçamento real de **`1 MB`** (`990 KB` WebP + até `256 KB` de áudio Opus 48 kHz VBR adaptativo 64/48/36 kbps sincronizado via `PTS - STARTPTS` por até **60 segundos**).
  - Pipeline 100% em streaming (1 único `Bitmap` reutilizado na GPU + decodificação/criptografia em blocos de `16–24 KB`), eliminando picos no heap Java de `256 MB` do WhatsApp (`OutOfMemoryError`).
- **Chave Liga/Desliga Simples no Painel:** ative ou desative apenas as figurinhas com som (`/figsom` e `Fig. c/ Som`) com 1 toque quando desejar, mantendo `/fig` ativo normalmente.
- **Comandos no WhatsApp com prefixo `/` (funcionam na legenda da foto/vídeo/álbum ou respondendo/marcando a mídia):**
  - **`/fig`** — transforma foto, GIF ou vídeo (padrão 6s, até 10s) em figurinha 512×512 com metadados EXIF personalizados (Pacote e Autor) e envia direto na conversa.
    - Aceita modos (`cortar` padrão, `inteiro`/`ajustar` com bordas transparentes, `esticar`, `redondo`), trecho de vídeo (`/fig 2-7` ou `/fig 5s`), cor e legenda estilo meme (`/fig redondo amarelo bom dia`).
  - **`/figsom`** — cria figurinha **com áudio** 🔊 (enviando/respondendo a um vídeo/álbum com `/figsom`, ou respondendo a um áudio).
    - Aceita trecho (`/figsom 3-8`), `/figsom parada` (quadro do vídeo vira figurinha parada com até 10s de som) e `/figsom longo` (até 15s animada / 20s parada).
  - **`/limites`** — informa no chat todos os limites de foto (100 KB), vídeo/GIF (até 10s, 500 KB, entrada até 64 MB) e áudio (Ogg/Opus 48 kHz até 256 KB).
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
- **Verificador de Atualizações preciso:** notifica exclusivamente quando uma Release oficial publicada no GitHub Releases já possui o `.apk` pronto para download (sem alertas falsos durante builds em andamento ou falhas de CI).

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

- **WhatsApp:** `2.26.40.xx` até **`2.26.48.xx`**
- **WhatsApp Business:** `2.26.40.xx` até **`2.26.48.xx`**
