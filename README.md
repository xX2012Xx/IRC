# PugIRC

Un mod client-side para Minecraft Fabric que añade un chat IRC global, permitiendo a los jugadores comunicarse entre distintos servidores, singleplayer, e incluso desde Discord — todo en tiempo real.

## Características

### Chat IRC Global
- Envía y recibe mensajes a través de un canal IRC compartido, accesible desde cualquier servidor de Minecraft o mundo singleplayer.
- Los mensajes aparecen en el chat con nombres de usuario coloreados y el prefijo `§5IRC§7 >>`.
- Activa el **Modo IRC** para redirigir toda la entrada del chat al IRC en lugar del chat del juego.

### Puente con Discord
- Vincula automáticamente tu cuenta de Discord a través de Discord IPC (pipe de Rich Presence).
- Los mensajes de usuarios de Discord aparecen etiquetados como `[Discord]` en el chat IRC.
- Compatible con Windows (Named Pipes), Linux/macOS (Unix Domain Sockets) y entornos Flatpak (puente TCP con socat).

### Mensajes Directos (DMs)
- Envía mensajes privados a cualquier usuario de IRC conectado.
- Recibe notificaciones de DMs con un sonido de alerta.
- Historial por conversación almacenado en memoria.

### Notificaciones de Menciones y Respuestas
- Reproduce un sonido cuando alguien menciona tu nombre de usuario, alias o nombre de Discord vinculado en un mensaje.
- También se activa cuando un usuario de Discord responde a tu mensaje (el patrón `-> TuNombre`).
- Se puede activar/desactivar mediante comando.

### Vista Previa de Imágenes y GIFs al Pasar el Mouse
- Al pasar el mouse sobre enlaces de imágenes/GIFs en el chat se muestra una vista previa inline.
- Soporta: `.png`, `.jpg`, `.gif`, `.webp`, `.bmp`, archivos adjuntos de Discord, Imgur, Tenor, Giphy, Gyazo, Catbox, Lightshot, y más.
- Los GIFs animados se reproducen en tiempo real dentro de la vista previa.
- Sin caché en disco — las imágenes se cargan en memoria solo mientras se está hovereando y se liberan inmediatamente al mover el mouse.

### Presencia de Usuarios
- Ve quién está conectado con el comando `/ircusers`.
- Anuncios de entrada/salida cuando los usuarios se conectan o desconectan (se puede desactivar).

### Personalización por Usuario (Lado del Servidor)
- Colores de nombre personalizados por jugador (obtenidos del servidor).
- Alias personalizados — muestra un nombre diferente en el chat.
- Sistema de baneo — los usuarios baneados no pueden enviar mensajes.

### Comunicación Segura
- Todas las llamadas a la API pasan por un handshake seguro basado en sesiones con verificación HWID.

---

## Requisitos

| Requisito | Versión |
|---|---|
| **Minecraft** | 1.21.10 |
| **Java** | 21 o superior |
| **Fabric Loader** | 0.16.14 o superior |
| **Fabric API** | Cualquier versión para 1.21.10 |

### Opcional
- **Discord** ejecutándose en la misma máquina (para la función de vinculación automática del puente de Discord).

---

## Instalación

1. Instala [Fabric Loader](https://fabricmc.net/use/installer/) para Minecraft 1.21.10.
2. Descarga y coloca [Fabric API](https://modrinth.com/mod/fabric-api) en tu carpeta `mods/`.
3. Coloca el archivo `pugirc-1.0.0.jar` en tu carpeta `mods/`.
4. Inicia el juego.

El mod se activa automáticamente al iniciar. Verás `§5IRC§7 >> IRC relay ready` en el chat cuando esté conectado.

---

## Comandos

| Comando | Descripción |
|---|---|
| `/irc` | Activa/desactiva el Modo IRC. Cuando está activado, todos los mensajes del chat se envían al IRC en lugar del juego. |
| `/irc <mensaje>` | Envía un mensaje único al IRC sin activar el Modo IRC. |
| `/ircusers` | Lista todos los usuarios de IRC actualmente conectados. |
| `/ircdm <usuario> <mensaje>` | Envía un DM privado a un usuario específico. |
| `/ircstatus` | Muestra el estado actual de la conexión IRC y el modo. |
| `/irctoggle` | Muestra todas las opciones de toggle disponibles. |
| `/irctoggle announce` | Activa/desactiva los mensajes de anuncio de entrada/salida. |
| `/irctoggle dm` | Activa/desactiva los sonidos y mensajes de notificación de DMs. |
| `/irctoggle mentions` | Activa/desactiva el sonido de mención/respuesta. |

---

---

## Compilar desde el Código Fuente

```bash
cd IRC
./gradlew build
```

---

## Licencia

CC0-1.0
