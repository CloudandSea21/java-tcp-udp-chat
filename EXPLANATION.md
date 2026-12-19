# EXPLANATION — how this project works, line by line

This document is written for someone who has **never done socket programming**.
Read it in order. By the end you should be able to open any of the four files
and explain what every part does and why it is there.

**Contents**

1. [Five ideas you need first](#1-five-ideas-you-need-first)
2. [The shared text protocol](#2-the-shared-text-protocol)
3. [Walkthrough: `tcp/TcpServer.java`](#3-walkthrough-tcptcpserverjava)
4. [Walkthrough: `tcp/TcpClient.java`](#4-walkthrough-tcptcpclientjava)
5. [Walkthrough: `udp/UdpServer.java`](#5-walkthrough-udpudpserverjava)
6. [Walkthrough: `udp/UdpClient.java`](#6-walkthrough-udpudpclientjava)
7. [TCP vs UDP, using our code](#7-tcp-vs-udp-using-our-code)
8. [15 questions a teacher might ask](#8-15-questions-a-teacher-might-ask)
9. [Splitting the presentation between six people](#9-splitting-the-presentation-between-six-people)

---

## 1. Five ideas you need first

### 1.1 IP address and port

An **IP address** finds a *computer* on the network. A **port** finds a
*program* on that computer. Think of the IP as a building address and the port
as a flat number inside it.

`127.0.0.1` is a special IP meaning "this computer". That is why the whole demo
works on one laptop with no network.

Our TCP app uses port **5000** and our UDP app uses port **6000**. Different
numbers mean both can run at the same time without clashing.

### 1.2 A socket

A **socket** is the programming object that lets your code put data onto the
network and take data off it. Java has two completely different kinds:

- `Socket` / `ServerSocket` → **TCP**. A pipe between exactly two programs.
- `DatagramSocket` → **UDP**. A mailbox that any program can post a letter to.

### 1.3 Client and server

The **server** is the program that starts first and waits. The **clients** are
the programs that come and go.

In our chat, clients **never talk to each other directly**. Alice's message goes
to the server, and the server copies it to Bob and Carol. This is called a
*star* topology, and it is why the server is sometimes called a "relay" or a
"post office".

```
   Alice  --+                    +--  Bob
            +-->  SERVER  -------+
   Carol  --+                    +--  (and back to Alice)
```

### 1.4 Threads and "blocking"

Some network calls **block**: they stop the program and wait. `accept()` waits
for a client. `readLine()` waits for a message. `receive()` waits for a packet.

A program that is blocked does nothing else — including redrawing its window. So
every blocking call in this project happens on a **background thread**, leaving
the main thread free.

A **thread** is a second (or third, or fourth) line of execution inside the same
program. Our TCP server runs one thread *per connected client*, which is why
three people can chat at once.

### 1.5 The Swing thread (very important)

Swing has one special thread called the **Event Dispatch Thread**, or **EDT**.
It draws the window and handles clicks.

> **The rule: only the EDT may read or change a Swing component.**

Our chat messages arrive on a *background* thread, so that thread may **not**
call `chatArea.append(...)` directly. Instead it says:

```java
SwingUtilities.invokeLater(() -> chatArea.append(text + "\n"));
```

`invokeLater` means *"Swing, please run this small piece of code on the EDT when
you get a moment."* Breaking this rule does not usually crash immediately — it
causes rare, random, unreproducible bugs like a frozen or half-drawn window,
which is exactly the kind of bug you cannot fix the night before a demo.

Every `log()`, `appendChat()`, `refreshClientList()`, `setOnlineCount()` and
`setConnectedState()` method in this project exists mainly to wrap one
`invokeLater` so the rest of the code stays readable.

---

## 2. The shared text protocol

A **protocol** is just an agreement about what the bytes mean. Ours is five
lines of plain text, identical in both apps:

| Message | Direction | Meaning |
|---|---|---|
| `JOIN:<name>` | client → server | I am joining, my name is `<name>` |
| `MSG:<name>:<text>` | client → server → **everyone** | A chat message |
| `LEAVE:<name>` | client → server | I am leaving |
| `COUNT:<n>` | server → clients | `<n>` people are online right now |
| `PING:<name>` | client → server | **UDP only** — "I am still alive" |

### Why a text protocol?

Because you can read it. If something goes wrong you can print the line and
instantly see what was wrong with it. A binary protocol would be smaller and
faster, and completely opaque to a beginner.

### Why `split(":", 3)` and not `split(":")`?

Look at this message:

```
MSG:Alice:the meeting is at 10:30
```

A plain `split(":")` gives **five** pieces and the text is destroyed. The `3`
means *"give me at most three pieces"*, so we get exactly:

```
[0] = "MSG"
[1] = "Alice"
[2] = "the meeting is at 10:30"
```

This is why both clients and both servers always use `split(":", 3)`. (We also
strip `:` out of usernames in `connect()` for the same reason.)

### Why does the sender see their own message come back?

When Bob clicks Send, `sendChatMessage()` does **not** add the text to Bob's own
chat area. It only sends it to the server, and waits for the server to broadcast
it back.

That is deliberate: it means **every client shows messages in the exact same
order** (the order the server saw them), and there is only one piece of code
that displays messages instead of two that could disagree.

### Why does the server send `COUNT:<n>`?

The requirement says *"a client can only send messages if there are other
connected clients"*. A client has no way to know how many other people exist, so
the server tells it after every join and every leave. The client stores the
number and does:

```java
sendButton.setEnabled(connected && count >= 2);
```

`>= 2` and not `>= 1`, because the count **includes you**. Being alone means
`COUNT:1`.

---

## 3. Walkthrough: `tcp/TcpServer.java`

This is the post office. It is the only program that talks to everybody.

### 3.1 The fields at the top

```java
static final int PORT = 5000;
private final List<ClientHandler> clients = new ArrayList<>();
```

`clients` is the list of everybody who has sent `JOIN`. It is the single most
important variable in the file.

**Why every access is wrapped in `synchronized (clients)`:** there is one thread
per client, and they all add to and remove from this one list. If two threads
change an `ArrayList` at the same instant, it can be left in a corrupted state.
`synchronized` means *"only one thread inside this block at a time"*.

### 3.2 `main` and `buildGui`

`main` wraps everything in `SwingUtilities.invokeLater` so the window is built on
the EDT (see §1.5), then calls `buildGui()` and `startServer()`.

`buildGui()` makes the window: a `JList` on the left showing connected clients,
and a `JTextArea` on the right showing the log.

Note the pair:

```java
clientListModel = new DefaultListModel<>();   // the DATA
clientList = new JList<>(clientListModel);    // the WIDGET that shows it
```

In Swing you do not add rows to the list widget. You add them to the *model*, and
the widget redraws itself. This split is called Model–View.

### 3.3 `startServer` and `acceptLoop`

```java
Thread acceptThread = new Thread(this::acceptLoop, "accept-loop");
acceptThread.setDaemon(true);
acceptThread.start();
```

`accept()` blocks, so it must not run on the EDT or the window would freeze
forever. `setDaemon(true)` means *"do not keep the program alive just for this
thread"* — so closing the window really exits.

Inside `acceptLoop`:

```java
serverSocket = new ServerSocket(PORT);     // open the door on port 5000
while (true) {
    Socket socket = serverSocket.accept(); // blocks until someone knocks
    ClientHandler handler = new ClientHandler(socket);
    new Thread(handler, "client-" + handler.address).start();
}
```

**The key idea:** `ServerSocket` is only a doorman. It never carries chat data.
Each `accept()` returns a **brand-new `Socket`** that belongs to one client, and
that client gets its own thread. Three clients means one `ServerSocket` and
three `Socket`s on three threads.

### 3.4 `handleMessage` — the brain

One method, three cases, matching the protocol:

- **`JOIN:`** — store the name, add the handler to `clients`, log it, refresh the
  GUI list, then `broadcast("JOIN:" + name)` and `broadcast("COUNT:" + …)`.
  Note the client only becomes "connected" *here*, not when the socket was
  accepted.
- **`MSG:`** — `split(":", 3)`, log it, and `broadcast(message)` unchanged. This
  one line is the whole "message appears on all clients" requirement.
- **`LEAVE:`** — call `removeClient`.

Anything else is ignored on purpose. A server should never crash because
somebody sent it nonsense.

### 3.5 `broadcast`

```java
List<ClientHandler> snapshot;
synchronized (clients) { snapshot = new ArrayList<>(clients); }
for (ClientHandler client : snapshot) client.send(message);
```

**Why copy the list first?** Sending can be slow. If we held the lock while
sending, one slow client would block every other thread that needs the list. We
hold the lock just long enough to take a photocopy, then send outside it.

### 3.6 `removeClient`

This is called from **two** places: a polite `LEAVE`, and the `finally` block
when a socket dies. Both need identical clean-up, so the code lives once.

```java
wasConnected = clients.remove(handler);
handler.closeSocket();
if (!wasConnected) return;
```

`remove()` returns `false` if the handler was not in the list. That happens when
this method runs twice for the same client (once for `LEAVE`, then again when
closing the socket makes `readLine()` return). The `if` makes the second run a
harmless no-op, so nobody gets told "Carol left" twice.

### 3.7 `refreshClientList` and `log`

Both build their text **first**, then hand the GUI update to the EDT with
`invokeLater`. They are called from client threads, so this is mandatory (§1.5).

`refreshClientList` produces the rows the assignment asks for:

```java
rows.add(client.name + "   (" + client.address + ")");   // Alice   (127.0.0.1:54321)
```

### 3.8 The `ClientHandler` inner class

Everything the server knows about **one** client.

```java
this.address = socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
```

`getInetAddress()` is *which machine* connected; `getPort()` is *which port on
that machine* it used. Every client gets a different random local port, which is
why three clients on one laptop show as `127.0.0.1:54321`, `127.0.0.1:54322`,
and so on. Together the pair uniquely identifies a client.

`run()` is the body of that client's thread:

```java
in  = new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF_8));
out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), UTF_8), true);

String line;
while ((line = in.readLine()) != null) {
    handleMessage(line, this);
}
```

A socket carries raw **bytes**. `InputStreamReader` turns bytes into characters,
and `BufferedReader` turns characters into whole **lines**. `PrintWriter` does
the reverse. We name UTF-8 explicitly on both sides so they always agree.

The `true` on `PrintWriter` is **autoflush**: `println` sends immediately instead
of waiting for the buffer to fill. Forget it, and messages appear to "stick"
until something else happens — a classic beginner bug.

`readLine()` returns `null` when the client closes politely, which ends the loop.

Finally:

```java
} catch (IOException e) {
    log("Connection error with " + name + …);
} finally {
    removeClient(this);
}
```

**This is what makes the server crash-proof.** If a client is killed, its socket
breaks and `readLine()` throws. The exception kills only *this* thread; the
`catch` logs it, the `finally` cleans up, and every other client keeps chatting.
The server itself never notices.

---

## 4. Walkthrough: `tcp/TcpClient.java`

### 4.1 Fields

```java
private volatile boolean connected = false;
private int onlineCount = 0;
```

`volatile` matters: `connected` is written by the EDT (button clicks) and read by
the receive thread. Without `volatile`, one thread can keep working from a stale
cached copy and never notice the value changed.

### 4.2 `buildGui`

Three regions in a `BorderLayout`:

- **NORTH** — name, IP, port, Connect, Disconnect, and the `Online: n` label
- **CENTER** — the chat transcript (read-only `JTextArea` in a `JScrollPane`)
- **SOUTH** — the message box and the Send button

Two details worth defending:

```java
messageField.addActionListener(e -> sendChatMessage());
```

Pressing Enter does the same as clicking Send. It cannot bypass the disabled
button, because `sendChatMessage()` re-checks the rule itself.

```java
frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
frame.addWindowListener(new WindowAdapter() {
    public void windowClosing(WindowEvent e) {
        disconnect(null);
        frame.dispose();
        System.exit(0);
    }
});
```

We *refuse* the default close behaviour so we can run our own code first. Without
this, closing the window would leave the server waiting for a socket to break
instead of being told `LEAVE`.

### 4.3 `connect`

Validate, then connect:

```java
socket = new Socket(ip, port);
```

**That one line is the TCP three-way handshake.** It either returns a working
connection or throws `IOException`. This is why a TCP client knows *immediately*
if the server is not running — and we show that as a dialog box.

Then we wrap the streams, flip the GUI to the connected state, send `JOIN`, and
start the receive thread.

### 4.4 `receiveLoop`

```java
while ((line = in.readLine()) != null) handleMessage(line);
```

Runs forever on the background thread. `readLine()` blocks, which is exactly why
this is not on the EDT.

```java
} catch (IOException e) {
    if (connected) disconnect("*** Connection lost: " + e.getMessage());
}
```

The `if (connected)` guard matters. Our own `disconnect()` closes the socket,
which makes this blocked `readLine()` throw. Without the guard we would print
"Connection lost" every time the user clicked Disconnect on purpose.

### 4.5 `handleMessage`

The mirror of the server's version — it turns protocol lines into readable text:

| Received | Shown |
|---|---|
| `MSG:Bob:hi` | `[Bob] hi` |
| `JOIN:Bob` | `*** Bob joined the chat` |
| `LEAVE:Bob` | `*** Bob left the chat` |
| `COUNT:3` | updates the label and the Send button |

### 4.6 `sendChatMessage`

```java
if (!connected || onlineCount < 2) return;
…
out.println("MSG:" + name + ":" + text);
messageField.setText("");
```

The guard enforces the "only if others are connected" rule a second time, in code
rather than just in the greyed-out button. We clear the box but **do not** print
the message locally — we wait for the server to echo it (§2).

### 4.7 `disconnect`

```java
connected = false;          // stop receiveLoop reporting a second time
out.println("LEAVE:" + name);
socket.close();             // also wakes the blocked readLine()
```

Called from three places (the button, the window's X, and a lost connection), so
all three end in the same tidy state.

---

## 5. Walkthrough: `udp/UdpServer.java`

Open this next to `TcpServer.java`. The window code, the protocol, `broadcast`,
`removeClient`, `countClients`, `refreshClientList` and `log` are **the same**.
Only the networking differs — that is the whole point.

### 5.1 The big idea: UDP has no connections

TCP's `accept()` handed us a `Socket`, and when that socket broke we *knew* the
client was gone.

UDP has nothing of the sort. There is **one** `DatagramSocket` on port 6000, and
every packet from every client arrives through it. A packet is a lump of bytes
with a return address written on it. Nobody connects and nobody disconnects.

So this server **fakes** a connection list:

- `JOIN:` arrives → write down the sender's IP + port and call that a client
- `LEAVE:` arrives → cross it off
- silence for 15 seconds → cross it off, because a crashed client can never send
  `LEAVE`

### 5.2 Extra constants

```java
static final int BUFFER_SIZE = 1024;      // biggest packet we will accept
static final long TIMEOUT_MS = 15000;     // 15s of silence = dead
static final long CHECK_EVERY_MS = 5000;  // how often we look for dead clients
```

`BUFFER_SIZE` has no TCP equivalent. A TCP stream is endless, so you just keep
reading. A UDP packet must be read into a buffer you prepared **in advance**, and
anything longer than the buffer is **silently cut off**.

### 5.3 `startServer` — two threads, not one per client

```java
new Thread(this::receiveLoop,  "receive-loop").start();
new Thread(this::timeoutLoop,  "timeout-checker").start();
```

Compare with TCP: *one thread per client*. Here it is **two threads total, no
matter how many clients**, because there is only one socket to read from. The
second thread exists only to remove dead clients — TCP needs no such thread.

### 5.4 `receiveLoop`

```java
serverSocket = new DatagramSocket(PORT);
while (true) {
    byte[] buffer = new byte[BUFFER_SIZE];
    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
    serverSocket.receive(packet);

    String message = new String(packet.getData(), 0, packet.getLength(), UTF_8);
    handleMessage(message, packet.getAddress(), packet.getPort());
}
```

Four things to notice:

1. **No `accept()`**, no per-client socket, no per-client thread.
2. `receive(packet)` fills in both the **data** and the **sender's address and
   port**. That return address is the only reason we can reply at all.
3. `packet.getLength()` is how many bytes *actually* arrived. The rest of the
   1024-byte buffer is empty and must be excluded, or you get a string full of
   `\0` characters. Another classic beginner bug.
4. We make a **fresh** `byte[]` each loop, so a long packet cannot leave stale
   characters behind a shorter one.

### 5.5 `handleMessage` and `findClient`

```java
ClientInfo client = findClient(address, port);
if (client != null) client.lastSeenTime = System.currentTimeMillis();
```

**Address + port is the UDP stand-in for a TCP connection.** Any packet at all
proves the sender is alive, so we refresh the timer first.

The cases are the TCP ones plus two defences UDP forces on us:

- a **duplicate `JOIN`** from a client we already know is ignored — UDP really
  can deliver the same packet twice;
- a `MSG:` from an address that never joined is **dropped** rather than
  broadcast.

And one extra case:

```java
} else if (message.startsWith("PING:")) {
    // nothing to do: lastSeenTime was already refreshed above
}
```

### 5.6 `send` — the UDP ritual

```java
byte[] data = message.getBytes(UTF_8);
DatagramPacket packet = new DatagramPacket(data, data.length, client.ipAddress, client.port);
serverSocket.send(packet);
```

Every single message needs all three steps: convert to bytes, wrap in a packet,
**write the destination on it**. In TCP the destination was implied by the
connection and one `out.println(...)` was enough.

`send()` returns as soon as the operating system takes the packet. It does
**not** wait for the client to get it, and it does **not** tell us if it was lost.
There is no acknowledgement anywhere in UDP.

### 5.7 `timeoutLoop` — the part TCP does not need

```java
Thread.sleep(CHECK_EVERY_MS);
long now = System.currentTimeMillis();

List<ClientInfo> deadClients = new ArrayList<>();
synchronized (clients) {
    for (ClientInfo client : clients)
        if (now - client.lastSeenTime > TIMEOUT_MS) deadClients.add(client);
}
for (ClientInfo client : deadClients) removeClient(client, "timed out");
```

**Why collect first and remove afterwards?** `removeClient()` modifies the list,
and modifying a list while looping over it throws
`ConcurrentModificationException`. So we gather the victims, finish the loop,
then remove them.

Because we check every 5 seconds for 15 seconds of silence, a dead client
disappears somewhere between 15 and 20 seconds later. Our test measured 16.

### 5.8 `ClientInfo` vs `ClientHandler`

| `TcpServer.ClientHandler` | `UdpServer.ClientInfo` |
|---|---|
| owns a `Socket` | owns an `InetAddress` and an `int` |
| owns a `Thread` | owns nothing that runs |
| has `in` and `out` streams | has no streams |
| needs no "last seen" time | needs `lastSeenTime` |
| a real, living connection | a note saying "somebody at this address said hello recently" |

---

## 6. Walkthrough: `udp/UdpClient.java`

Open this next to `TcpClient.java`. The window is identical. Three things differ.

### 6.1 "Connect" barely does anything

```java
serverAddress = InetAddress.getByName(ip);   // looks up the address, contacts nobody
serverPort = port;
socket = new DatagramSocket();               // opens a LOCAL mailbox, touches no network
```

The empty `DatagramSocket()` constructor means *"give me any free local port"*.
Nothing is contacted. Compare with TCP's `new Socket(ip, port)`, which performs a
real handshake and throws if the server is absent.

**Consequence:** if the UDP server is switched off, Connect still "succeeds", the
`JOIN` packet vanishes into nothing, and the window simply sits at `Online: 0`
forever with no error. That is why the client prints this honest line:

```
*** (UDP has no connection: if the server is off, nothing will happen
     and no error will appear)
```

Receiving `COUNT:` is our *only* proof that the server exists at all.

### 6.2 Order of operations in `connect`

The receive thread is started **before** `JOIN` is sent, so the server's reply
cannot arrive before we are ready to read it.

### 6.3 `pingLoop` — the heartbeat

```java
while (connected) {
    Thread.sleep(PING_EVERY_MS);          // 5 seconds
    if (connected) sendToServer("PING:" + name);
}
```

`TcpClient` has no such method. A TCP connection proves by itself that both ends
are alive; a UDP server has no way to tell a quiet client from a dead one.

**Why 5 seconds against a 15-second timeout?** It leaves room for **two
consecutive lost PINGs** before the server gives up on us — which, this being
UDP, can genuinely happen.

### 6.4 `receiveLoop`

```java
socket.receive(packet);
String message = new String(packet.getData(), 0, packet.getLength(), UTF_8);
handleMessage(message);
```

No `readLine()`, no newlines, no stream to reassemble: UDP delivers whole
packets or nothing at all. Simpler code — but no guarantee anything ever arrives.

### 6.5 `disconnect` — order matters

```java
sendToServer("LEAVE:" + name);   // send FIRST, while the socket is still open
connected = false;               // stops pingLoop, silences receiveLoop
socket.close();                  // wakes the blocked receive()
```

If you closed the socket first, `sendToServer` would fail and the server would
keep showing you for 15 seconds until the timeout fired.

---

## 7. TCP vs UDP, using our code

### 7.1 Connection

| | TCP (`tcp/`) | UDP (`udp/`) |
|---|---|---|
| Server opens | `new ServerSocket(5000)` | `new DatagramSocket(6000)` |
| Accepting a client | `serverSocket.accept()` returns a **new `Socket`** per client | nothing — packets just arrive |
| Client connects | `new Socket(ip, port)` performs a real handshake | `new DatagramSocket()` opens a local mailbox and contacts nobody |
| Sockets for 3 clients | 1 `ServerSocket` + 3 `Socket`s | 1 `DatagramSocket`, total |
| Threads for 3 clients | 1 accept thread + 3 client threads | 1 receive thread + 1 timeout thread, whatever the client count |
| "Who is connected?" | the `clients` list *is* the live connections | a hand-maintained list of `address:port` notes |
| Server off when you connect | error dialog **immediately** | no error ever; the window sits at `Online: 0` |

**The sentence to remember:** TCP is a *phone call* — you dial, it rings, someone
answers, and you both know when the other hangs up. UDP is *postcards* — you
write an address and drop it in a box, and nobody confirms anything.

### 7.2 Reliability

| | TCP | UDP |
|---|---|---|
| Lost data | retransmitted by the OS; your code never sees a loss | gone forever, silently |
| Order | guaranteed in order | may arrive out of order |
| Duplicates | removed by the OS | possible — which is why `handleMessage` ignores a repeated `JOIN` |
| Acknowledgements | built in, invisible to us | none at all |
| Message boundaries | none — a *stream* of bytes, so we rely on `readLine()` and newlines | preserved — one `send` = one `receive` |
| Size limit in our code | none; the stream is endless | `BUFFER_SIZE = 1024`; longer packets are cut off |

**We deliberately do not fix any UDP weakness.** There are no sequence numbers,
no acknowledgements and no retransmissions anywhere in `udp/`. If the
`MSG:Bob:hello` packet is lost, that message is gone and *nobody is told* — not
even Bob, whose own echo never comes back. Demonstrating that honestly is worth
more marks than hiding it.

### 7.3 Data transmission

**TCP — write into an open pipe:**

```java
out.println("MSG:" + name + ":" + text);
```

One line. The destination is implied by the connection. Newlines separate
messages, which is what `readLine()` looks for.

**UDP — address and post every message:**

```java
byte[] data = message.getBytes(UTF_8);
DatagramPacket packet = new DatagramPacket(data, data.length, serverAddress, serverPort);
socket.send(packet);
```

Three steps, every single time, because there is no connection to send it down.

**Broadcasting:** both servers loop over their client list and send once per
client. Neither app uses a real "send to everyone" feature — TCP has none, and
although UDP does have a broadcast mode, using it would deliver to machines that
are not even in the chat. Our loop is clearer and works identically in both apps.

### 7.4 Error handling

| Situation | TCP | UDP |
|---|---|---|
| Client clicks **Disconnect** | sends `LEAVE`, closes the socket | sends `LEAVE`, closes the socket — **same** |
| Client closes its **window** | `windowClosing` sends `LEAVE` | **same** |
| Client **process is killed** | socket breaks, `readLine()` throws, `catch` + `finally` remove it **instantly** | nothing happens for ~15s, then `timeoutLoop` removes it |
| Server is **switched off** | client's `readLine()` returns `null` → *"Server closed the connection"* | client notices **nothing**; it keeps sending into the void |
| Garbage message arrives | ignored by `handleMessage` | ignored, plus packets from non-joined addresses are dropped |
| One client misbehaves | only its own thread is affected | the shared receive loop must never throw, so every case is guarded |

**Where the error handling lives:**

- TCP: `catch (IOException)` + `finally { removeClient(this); }` inside
  `ClientHandler.run()`. The broken connection *reports itself*.
- UDP: `timeoutLoop()` plus `lastSeenTime`. Nothing reports itself, so we
  **poll** for silence.

That one row — *"client process is killed"* — is the clearest single difference
between the two apps, and it is the best thing to show live in the demo.

### 7.5 So when would you actually use UDP?

Not for chat. Chat wants reliability, so TCP is the right tool, and our UDP
version has to rebuild a weak imitation of TCP's connection tracking by hand.

UDP wins when **late data is worse than lost data**: live video and voice calls,
online game positions, DNS lookups. In a voice call, re-sending a syllable from
two seconds ago is useless — you would rather drop it and stay in sync. UDP is
also smaller (8-byte header vs 20) and has no handshake, so it starts instantly.

---

## 8. 15 questions a teacher might ask

**1. What is the difference between `ServerSocket` and `Socket`?**
`ServerSocket` only listens and accepts; it never carries chat data. Each
`accept()` returns a `Socket`, which is the actual two-way pipe to one client.
Our server has one `ServerSocket` and one `Socket` per connected client.

**2. Why does each TCP client get its own thread?**
Because `readLine()` blocks. With a single thread the server would sit waiting
for Alice and be unable to serve Bob. One thread per client means all three can
chat simultaneously, and if one client's thread dies the others are untouched.

**3. Why must you use `SwingUtilities.invokeLater`?**
Swing components may only be touched by the Event Dispatch Thread. Our messages
arrive on background threads, so they schedule the GUI update with
`invokeLater` instead of doing it directly. Breaking this rule causes rare,
random, unreproducible bugs such as a frozen or half-drawn window.

**4. How does a message sent by one client reach all the others?**
It does not go client-to-client. The client sends `MSG:name:text` to the
**server**; the server's `handleMessage` calls `broadcast()`, which loops over
the list of connected clients and sends that same line to every one of them —
including the original sender, which is why you see your own message.

**5. How does the server know a client's IP address and port?**
In TCP, from the accepted socket: `socket.getInetAddress()` and
`socket.getPort()`. In UDP, from the received packet: `packet.getAddress()` and
`packet.getPort()`. Both are displayed in the server's client list as
`name (IP:port)`.

**6. Why does the Send button need `count >= 2` and not `count >= 1`?**
Because the count the server sends includes you. `COUNT:1` means you are alone,
so there is nobody to send to and the button is greyed out.

**7. What happens if a client is killed without disconnecting?**
In **TCP**, its socket breaks, `readLine()` throws `IOException`, the `catch`
logs it and the `finally` calls `removeClient()` — removal is instant. In
**UDP**, nothing happens at all until `timeoutLoop` notices 15 seconds of
silence and removes it, which takes 15–20 seconds.

**8. Why does the UDP version need PING but the TCP version does not?**
A TCP connection proves by itself that both ends are alive, and breaks loudly
when one dies. UDP has no connection, so a client that stops talking is
indistinguishable from one that died. `PING` every 5 seconds is the client
proving it still exists.

**9. Why 5 seconds for PING and 15 for the timeout?**
So two PINGs in a row can be lost without us being wrongly dropped. UDP really
does lose packets, so the margin must be more than one interval.

**10. Can UDP packets be lost? What does your code do about it?**
Yes — lost, duplicated, or out of order. We deliberately do nothing: no
acknowledgements, no retransmissions, no sequence numbers. A lost `MSG` is gone
and nobody is informed. The one concession is ignoring a duplicate `JOIN`, so a
repeated packet does not create a second copy of the same person.

**11. Why `synchronized (clients)`?**
Multiple threads add to and remove from that one list. Two simultaneous
modifications can corrupt an `ArrayList`. `synchronized` lets only one thread
into the block at a time. We also copy the list before sending, so a slow send
does not hold the lock.

**12. Why `split(":", 3)` instead of `split(":")`?**
The chat text may itself contain colons. `MSG:Alice:meet at 10:30` split without
a limit gives five pieces and loses the text; with a limit of 3 it gives exactly
`MSG`, `Alice`, and `meet at 10:30`.

**13. Why does the sender not print their own message directly?**
So every client displays messages in the same order — the order the server saw
them — and so there is only one piece of code that renders messages instead of
two that could disagree.

**14. How does your server avoid crashing when one client fails?**
Each TCP client runs on its own thread with `try/catch (IOException)` and a
`finally` that removes the client. An exception terminates only that one thread.
In UDP, the shared receive loop guards every case: unknown message types are
ignored and packets from addresses that never joined are dropped.

**15. Chat is a real use case — which protocol is correct, and why?**
TCP. Chat needs every message to arrive, exactly once, in order, and that is
precisely what TCP provides for free. Our UDP version has to rebuild a weak
imitation of connection tracking by hand and still cannot guarantee delivery.
UDP is the right choice when late data is worthless — live voice, video, game
state — where you would rather drop a packet than wait for it.

---

## 9. Splitting the presentation between six people

A suggestion, so nobody is left with nothing to say:

| Person | Owns | Key files / sections |
|---|---|---|
| 1 | The problem and the protocol | §1, §2 — IP/port, sockets, client-server, the five messages |
| 2 | TCP server | §3 — `ServerSocket`, `accept()`, thread per client, `broadcast` |
| 3 | TCP client | §4 — `new Socket(...)`, the receive thread, `COUNT` and the Send button |
| 4 | UDP server | §5 — one socket for all, the faked client list, `timeoutLoop` |
| 5 | UDP client | §6 — "Connect does nothing", `PING`, packets vs streams |
| 6 | Comparison and live demo | §7 and the demo script in README §7 — especially the kill-a-client test |

Everybody should be able to answer §8 — expect the teacher to pick a question and
aim it at whoever looks least prepared.

Search the code for **`// KEY CONCEPT:`** to find the lines worth knowing by
heart.
