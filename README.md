# KL-LAB

KL Remote — monitoramento de tela Android em tempo real, em três pedaços:

- `android/app/` — **KL Remote Builder** (app principal): dashboard preto com todos os dispositivos (online/offline, bateria, Wi-Fi/4G/5G, modelo, IP), tela ao vivo ao tocar no dispositivo e o ícone de build que gera APKs personalizados.
- `android/agent/` — **KL Remote Agent**: template do APK gerado. Lê a configuração embutida, começa a capturar a tela ao abrir e informa bateria/rede/ID ao servidor.
- `server/` — painel em Python (`aiohttp`). Mantém o registro de dispositivos, filtra os quadros por dispositivo assistido e serve um painel web com o mesmo desenho (lista de dispositivos + tela ao vivo).

## 1. Servidor público (Render) — qualquer lugar do mundo

O `render.yaml` na raiz sobe o servidor pelo Dockerfile em `server/` com HTTPS/WSS automático.

1. Abra https://render.com/deploy?repo=https://github.com/AizenVR/KL-LAB, entre com o GitHub e clique em **Apply**.
2. O serviço `kl-remote-lab` expõe `https://kl-remote-lab.onrender.com` (confira o subdomínio no painel; se for outro, ajuste `kl.defaultServer` em `android/gradle.properties` e faça push).
3. Token já definido em `render.yaml` (`KL_TOKEN=kl-7b3e9c1f4a26d58e`) e em `android/gradle.properties` (`kl.defaultToken`).

O plano free do Render hiberna sem tráfego; a primeira conexão pode levar até ~1 min para acordar. Para uso 24/7 sem dormir, troque `plan: free` por um pago.

O app já sai com `kl-remote-lab.onrender.com` e o token como padrão de dashboard e de geração de APK: não precisa digitar nada no aparelho.

## 1b. Servidor local (PC) ou VPS

Requer Python 3.11+ (ou Docker: `docker build -t kl-remote server/ && docker run -p 8765:8080 -e KL_TOKEN=SEU_TOKEN kl-remote`).

```bash
cd server
pip install -r requirements.txt
python kl_panel.py --port 8765 --token SEU_TOKEN
```

Config por variável de ambiente: `PORT` (padrão 8765), `HOST` (padrão 0.0.0.0), `KL_TOKEN` (vazio desliga a checagem). Flags `--port/--host/--token` sobrescrevem.

- Painel web: `http://localhost:8765/?token=SEU_TOKEN`
- Agentes conectam em `ws://<ip-do-pc>:8765/ws?role=agent&token=SEU_TOKEN`
- Sem token a checagem é desligada.

## 2. Builder (Android)

Requer Android SDK (platform 34) e JDK 17. Um comando constrói o agente e embute o template no gerador:

```bash
cd android
./gradlew :app:assembleDebug
```

APK em `android/app/build/outputs/apk/debug/app-debug.apk`. Instale no Android (minSdk 29).

Fluxo no app:

1. **Dashboard**: topo com título, estado da conexão e ícone de build. Lista todos os dispositivos com ponto online, bateria (ícone + %), rede (Wi-Fi/4G/5G/Celular), IP e modelo. Toque em um dispositivo abre a tela ao vivo dele. Voltar retorna à lista.
2. **Gerar APK** (ícone de cubo no topo, ou botão "Configurar servidor" quando vazio): informe `ip-do-pc:8765` e o token. **Gerar APK** salva `kl-remote-agent-AAAAMMDD-HHMMSS.apk` em Downloads; **Instalar agora** abre o instalador. Os mesmos campos alimentam a conexão do dashboard.

## 3. Agente gerado

Ao abrir o APK gerado, o app pede o consentimento de captura de tela do Android. Ao aceitar, a transmissão começa sozinha e a notificação fixa indica que está ativa. Ele envia `hello` com `id`, `name`, `model`, `battery`, `charging`, `network`, tamanho e fps; depois atualiza bateria/rede a cada 20 s (`info`). Botão **Parar** encerra.

O Android não deixa um app abrir ou capturar tela sem o toque no diálogo do sistema.

## Protocolo WebSocket

| Remetente | Mensagem |
|---|---|
| agente | texto `{"type":"hello","id":...,"name":...,"model":...,"battery":...,"charging":...,"network":...,"width":...,"height":...,"fps":...}` |
| agente | texto `{"type":"info","battery":...,"charging":...,"network":...}` (a cada 20 s) |
| agente | binário: quadro JPEG |
| painel | texto `{"type":"watch","id":"<id>"}` ou `{"type":"watch","id":null}` |
| servidor | texto `{"type":"devices","devices":[...]}` (toda mudança de lista/status) |
| servidor | binário: apenas quadros do dispositivo assistido |

Regras do servidor: um agente por `id` (o novo derruba o antigo), dispositivos offline permanecem na lista com `online:false`, o IP é o endereço remoto do socket do agente.

## Como o APK gerado é montado

1. O agente tem `assets/kl_config.json` sem compressão, com bloco fixo de 512 bytes: `KL-CFG-V1-` + JSON + espaços.
2. O gerador acha a entrada `assets/kl_config.json` pelo diretório central do ZIP, sobrescreve in-place com `{"server":...,"token":...}` (mesmo tamanho) e grava o CRC-32 novo no cabeçalho local e no diretório central.
3. Assina de novo com `apksig` (v2) usando a chave de laboratório `android/app/src/main/assets/kl_signing.p12` (alias `kl`, senha `kllab2026`). Troque a chave e a senha se for distribuir.
4. Salva em Downloads via MediaStore.

Ajustes de transmissão no topo de `ScreenShareService.kt`: `TARGET_FPS` (10), `MAX_WIDTH` (720), `JPEG_QUALITY` (55).
