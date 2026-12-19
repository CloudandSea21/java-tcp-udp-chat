# Java TCP & UDP Chat

Two small group-chat applications written in plain Java with a Swing GUI:

- **`tcp/`** — a chat built on TCP (connection-oriented, reliable)
- **`udp/`** — the same chat built on UDP (connectionless, unreliable)

Both apps look identical and speak the same text protocol. The **only** real
differences are the networking lines, so you can open `TcpServer.java` and
`UdpServer.java` side by side and see exactly what TCP gives you for free and
what UDP makes you build yourself.

Nothing is needed except a JDK. No Maven, no Gradle, no libraries.

---

## 1. What it does

| Requirement | How it is met |
|---|---|
| Server listens for clients | `ServerSocket` on port 5000 / `DatagramSocket` on port 6000 |
| Clients send messages to other clients | Clients send to the **server**, which forwards to everyone |
| Server shows connected clients with IP + port | The list on the left of the server window |
| A message appears on **all** clients | The server broadcasts every `MSG` to every client |
| Clients may join/leave at any time | Each TCP client has its own thread; the UDP server keeps a list it can add to and remove from |
| Send only works if others are online | Server sends `COUNT:<n>`; each client enables **Send** only when `n >= 2` |
| GUI in Swing | `JFrame`, `JList`, `JTextArea`, `JButton` — no JavaFX |

### The text protocol

Both apps use the same five messages. Each is one line of plain text.

| Message | Direction | Meaning |
|---|---|---|
| `JOIN:<name>` | client → server | I am joining, my name is `<name>` |
| `MSG:<name>:<text>` | client → server → everyone | A chat message |
| `LEAVE:<name>` | client → server | I am leaving |
| `COUNT:<n>` | server → clients | `<n>` people are online right now |
| `PING:<name>` | client → server | **UDP only:** "I am still alive" |

`PING` exists only in the UDP version, because a UDP server has no other way to
notice that a client has died. This is explained in detail in
[EXPLANATION.md](EXPLANATION.md).

---

## 2. Requirements

- **JDK 17 or newer** (tested on JDK 25)
- A desktop environment (the apps open windows)

Check your setup:

```
java -version
javac -version
```

---

## 3. Compile

Open a terminal in the project folder (the folder containing `tcp/` and `udp/`).

**Compile the TCP app:**

```
javac tcp/TcpServer.java tcp/TcpClient.java
```

**Compile the UDP app:**

```
javac udp/UdpServer.java udp/UdpClient.java
```

Or compile everything at once:

```
javac tcp/*.java udp/*.java
```

This creates `.class` files next to the `.java` files. There should be **no
output at all** — in Java, silence means success.

---

## 4. Run the TCP app

> ⚠️ **Start the server first.** A TCP client cannot connect to a server that
> is not running, and will show an error dialog if you try.

**Terminal 1 — the server:**

```
java -cp tcp TcpServer
```

**Terminal 2, 3, 4… — one client each:**

```
java -cp tcp TcpClient
```

`-cp tcp` means "look for classes in the `tcp` folder". Without it Java will not
find `TcpServer`.

In each client window:

1. Type a **Name** (e.g. `Alice`, `Bob`, `Carol`)
2. Leave **Server IP** as `127.0.0.1` and **Port** as `5000`
3. Click **Connect**

---

## 5. Run the UDP app

Same idea, different port. The UDP app can run at the same time as the TCP app,
because they use different port numbers.

**Terminal 1 — the server:**

```
java -cp udp UdpServer
```

**Terminal 2, 3, 4… — one client each:**

```
java -cp udp UdpClient
```

In each client window: type a **Name**, leave **Server IP** as `127.0.0.1` and
**Port** as `6000`, then click **Connect**.

> With UDP, clicking Connect when the server is **off** gives you no error at
> all — the window simply stays at `Online: 0` forever. That is not a bug; it is
> what "connectionless" means, and it is a great thing to point out in the demo.

---

## 6. Opening 3 clients for the demo

You need **four** terminals: one server and three clients.

### Windows (PowerShell), the quick way

From the project folder, this opens the server and three clients in separate
windows:

```powershell
Start-Process java -ArgumentList '-cp','tcp','TcpServer'
Start-Sleep -Seconds 2
Start-Process java -ArgumentList '-cp','tcp','TcpClient'
Start-Process java -ArgumentList '-cp','tcp','TcpClient'
Start-Process java -ArgumentList '-cp','tcp','TcpClient'
```

For the UDP demo, swap `tcp` for `udp` and `Tcp` for `Udp`:

```powershell
Start-Process java -ArgumentList '-cp','udp','UdpServer'
Start-Sleep -Seconds 2
Start-Process java -ArgumentList '-cp','udp','UdpClient'
Start-Process java -ArgumentList '-cp','udp','UdpClient'
Start-Process java -ArgumentList '-cp','udp','UdpClient'
```

### macOS / Linux

```
java -cp tcp TcpServer &
sleep 2
java -cp tcp TcpClient &
java -cp tcp TcpClient &
java -cp tcp TcpClient &
```

### The manual way (works everywhere)

Open four terminal windows, `cd` to the project folder in each, and run one
command per window.

---

## 7. Demo script

Arrange the windows so the server and all three clients are visible at once.

| # | Do this | What to point out |
|---|---|---|
| 1 | Connect **Alice** only | Server list shows `Alice (127.0.0.1:…)`. Alice's label reads `Online: 1` and **Send is greyed out** — she is alone. |
| 2 | Connect **Bob** | Both labels jump to `Online: 2` and **Send becomes clickable** in both windows. Alice's chat shows `*** Bob joined the chat`. |
| 3 | Connect **Carol** | `Online: 3`. The server list now shows three different ports — same IP, different port per client. |
| 4 | Send a message from Bob | It appears in **all three** windows, including Bob's own, because the server echoes it back. |
| 5 | Click **Disconnect** on Carol | The others see `*** Carol left the chat`, the count drops to 2, and the server removes her from the list. Alice and Bob keep chatting. |
| 6 | Click the **X** on Bob's window | Same clean result — the window sends `LEAVE` before closing. |
| 7 | Alice is alone again | `Online: 1` and **Send is greyed out** once more. |
| 8 | **The crash test:** reconnect Bob, then kill his process (Task Manager, or `Ctrl+C` in his terminal) | **TCP:** Bob disappears from the server list instantly. **UDP:** Bob stays in the list for about 15 seconds, then vanishes when the timeout fires. **This single difference is the best thing to show.** |

---

## 8. Troubleshooting

| Problem | Cause and fix |
|---|---|
| `Could not find or load main class TcpServer` | You forgot `-cp tcp`. Run `java -cp tcp TcpServer`. |
| `Server stopped: Address already in use` | A server is already running on that port. Close the old server window, or change `PORT` at the top of the file. |
| Client error: *Could not connect to 127.0.0.1:5000* | The TCP server is not running, or you typed the wrong port. Start the server first. |
| UDP client connects but stays at `Online: 0` | The UDP server is not running, or the port is wrong. UDP cannot report this as an error — check the server window. |
| **Send** stays greyed out | You are the only person online. Connect a second client. This is intended behaviour. |
| Windows Firewall asks for permission | Allow it for private networks. On `127.0.0.1` you can also just dismiss it. |
| A client vanished from the UDP server list for no reason | It was quiet for over 15 seconds and its `PING` packets were lost. Reconnect it. |

---

## 9. Files

```
tcp/TcpServer.java    TCP server: accepts connections, one thread per client
tcp/TcpClient.java    TCP client: Swing GUI + one socket
udp/UdpServer.java    UDP server: one socket for everyone, fake client list + timeout
udp/UdpClient.java    UDP client: Swing GUI + one socket + PING heartbeat
README.md             this file
EXPLANATION.md        beginner walkthrough, TCP vs UDP comparison, 15 exam questions
```

Every file is heavily commented. Lines marked **`// KEY CONCEPT:`** are the ones
worth knowing by heart for the presentation — search for that phrase to find
them all.
