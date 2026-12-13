package meshconsole.mesh;

import com.fazecast.jSerialComm.SerialPort;
import com.google.protobuf.ByteString;
import org.meshtastic.proto.AdminProtos.AdminMessage;
import org.meshtastic.proto.AdminProtos.SharedContact;
import org.meshtastic.proto.ChannelProtos.Channel;
import org.meshtastic.proto.ConfigProtos.Config;
import org.meshtastic.proto.MeshProtos.*;
import org.meshtastic.proto.ModuleConfigProtos.ModuleConfig;
import org.meshtastic.proto.Portnums.PortNum;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;

/** High-level operations on top of MeshSerial + MeshState. */
public class MeshClient implements MeshSerial.Listener {

    public interface ConnectionListener {
        void onConnectionChanged(boolean connected, String detail);
    }

    private final MeshState state;
    private final SecureRandom rnd = new SecureRandom();
    private MeshSerial serial;
    private ConnectionListener connListener = (c, d) -> { };
    /** All radio writes happen here so a slow or wedged device can never freeze the UI thread. */
    private final java.util.concurrent.ExecutorService sender = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mesh-sender"); t.setDaemon(true); return t;
    });

    // ---- automatic retry of failed / undelivered direct messages -----------
    private volatile boolean autoRetry = true;
    private volatile int maxAttempts = 6;          // total attempts incl. the first
    private volatile int retryDelaySec = 45;       // wait before re-sending (lets the mesh settle)
    private final java.util.concurrent.ScheduledExecutorService retryTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mesh-retry"); t.setDaemon(true); return t;
    });

    public MeshClient(MeshState state) {
        this.state = state;
        state.addListener(new MeshState.Listener() {
            @Override public void onMessage(ChatMessage m, boolean isNew) { if (!isNew) considerRetry(m); }
        });
        try { autoNodeInfo = autoNodeInfoPrefs().getBoolean("on", false); } catch (RuntimeException ignored) { }
        retryTimer.scheduleWithFixedDelay(this::seekNodeInfo, 90, AUTO_NODEINFO_SEC, java.util.concurrent.TimeUnit.SECONDS);
    }

    // ---- 1.29.4: ask nodes heard without a name for their node info, one at a time ----------------------------------
    static final int AUTO_NODEINFO_SEC = 60;            // one request a minute at most
    static final float AUTO_NODEINFO_MAX_UTIL = 20f;    // skip while the channel is busier than this (%)
    private volatile boolean autoNodeInfo;
    private final java.util.Set<Integer> nodeInfoAsked = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile String autoNodeInfoStatus = "";

    private java.util.prefs.Preferences autoNodeInfoPrefs() {
        return java.util.prefs.Preferences.userRoot().node("meshconsole-autonodeinfo-" + Integer.toHexString(meshconsole.DataDir.get().toString().toLowerCase().hashCode()));
    }
    public boolean autoNodeInfo() { return autoNodeInfo; }
    public String autoNodeInfoStatus() { return autoNodeInfoStatus; }
    public int autoNodeInfoAsked() { return nodeInfoAsked.size(); }
    public void setAutoNodeInfo(boolean on) {
        autoNodeInfo = on;
        try { autoNodeInfoPrefs().putBoolean("on", on); } catch (RuntimeException ignored) { }
        state.emitLog(on ? "Asking unnamed nodes for their node info: on (one a minute, paused while the channel is over " + (int) AUTO_NODEINFO_MAX_UTIL + "% busy)" : "Asking unnamed nodes for their node info: off");
    }

    /** Picks the most recently heard node that has no name, is heard over the air within reach, and hasn't been asked this session. */
    private void seekNodeInfo() {
        try {
            if (!autoNodeInfo || !isConnected()) return;
            NodeEntry me = state.myNode();
            if (me == null) return;
            if (me.channelUtil > AUTO_NODEINFO_MAX_UTIL) { autoNodeInfoStatus = String.format("paused: channel %.0f%% busy", me.channelUtil); return; }
            long now = System.currentTimeMillis();
            int reach = Math.max(1, hopLimit());
            NodeEntry pick = null; int waiting = 0;
            for (NodeEntry n : state.nodes()) {
                if (n.num == me.num || n.num == 0xffffffff || n.num == 0) continue;
                if (!n.longName.isBlank() || n.packetsSeen == 0 || n.viaMqtt) continue;
                if (now - n.lastLocalRx > 3600_000L || n.hopsAway < 0 || n.hopsAway > reach) continue;
                if (nodeInfoAsked.contains(n.num)) continue;
                waiting++;
                if (pick == null || n.lastLocalRx > pick.lastLocalRx) pick = n;
            }
            if (pick == null) { autoNodeInfoStatus = "nothing to ask (" + nodeInfoAsked.size() + " asked this session)"; return; }
            nodeInfoAsked.add(pick.num);
            requestNodeInfo(pick.num, true);
            autoNodeInfoStatus = "asked " + state.nodeName(pick.num) + "; " + (waiting - 1) + " more waiting";
        } catch (Throwable e) { autoNodeInfoStatus = "error: " + e.getMessage(); }
    }

    public void setAutoRetry(boolean on, int maxAttempts, int delaySec) {
        this.autoRetry = on; this.maxAttempts = Math.max(1, maxAttempts); this.retryDelaySec = Math.max(5, delaySec);
    }
    public boolean autoRetry() { return autoRetry; }
    public int maxAttempts() { return maxAttempts; }
    public int retryDelaySec() { return retryDelaySec; }

    /**
     * The firmware gives up on a DM after its own 3 retransmissions (MAX_RETRANSMIT). When that
     * happens, or a DM was transmitted but never acknowledged, send it again after a pause.
     */
    private final java.util.Map<Integer, Long> keySentTo = new java.util.concurrent.ConcurrentHashMap<>();

    private void considerRetry(ChatMessage m) {
        if (m.outgoing && !m.isBroadcast() && !m.noPki && m.status == ChatMessage.Status.FAILED
                && m.statusDetail.startsWith("PKI_SEND_FAIL_PUBLIC_KEY")) { resendAfterContact(m); return; }
        if (!autoRetry || !m.outgoing || m.isBroadcast() || m.noRetry || m.attempt >= maxAttempts) return;
        // 1.29.10: PKI_UNKNOWN_PUBKEY comes back from the other node: it got our DM but doesn't have OUR public key, so it
        // can't decrypt it. Send it our node info (which carries our key) – at most every 10 minutes per node – and retry
        // after a longer pause so the node info gets there first.
        boolean noKeyThere = m.status == ChatMessage.Status.FAILED && m.statusDetail.startsWith("PKI_UNKNOWN_PUBKEY");
        if (noKeyThere) {
            long now = System.currentTimeMillis();
            Long last = keySentTo.get(m.to);
            if (last == null || now - last > 600_000L) {
                keySentTo.put(m.to, now);
                try { requestNodeInfo(m.to, false); state.emitLog(state.nodeName(m.to) + " doesn't have our public key – sent it our node info before retrying"); }
                catch (IOException e) { state.emitLog("Couldn't send node info to " + state.nodeName(m.to) + ": " + e.getMessage()); }
            }
        }
        boolean failed = m.status == ChatMessage.Status.FAILED
                && (m.statusDetail.startsWith("MAX_RETRANSMIT") || m.statusDetail.startsWith("NO_ROUTE") || m.statusDetail.startsWith("TIMEOUT") || noKeyThere);
        boolean sentNoAck = m.status == ChatMessage.Status.TRANSMITTED;
        if (!failed && !sentNoAck) return;
        int delay = noKeyThere ? Math.max(90, retryDelaySec * 2) : failed ? retryDelaySec : retryDelaySec * 2;   // give an un-NAK'd packet longer
        final int attemptNow = m.attempt;
        retryTimer.schedule(() -> {
            // still not delivered, and this is still the latest attempt for that text/destination?
            if (m.status == ChatMessage.Status.DELIVERED || m.attempt != attemptNow) return;
            for (ChatMessage x : state.messages())
                if (x != m && x.outgoing && x.to == m.to && x.text.equals(m.text) && x.time > m.time) return;
            if (!isConnected()) return;
            try {
                ChatMessage r = sendText(m.text, m.to, m.channel);
                r.attempt = m.attempt + 1;
                if (r.status == ChatMessage.Status.QUEUED) r.statusDetail = "queued (retry " + r.attempt + "/" + maxAttempts + ")";
                state.updateMessage(r);
                if (m.status != ChatMessage.Status.FAILED) { m.status = ChatMessage.Status.FAILED; m.statusDetail = "no delivery ack – retried"; state.updateMessage(m); }
                state.emitLog("Auto-retry " + r.attempt + "/" + maxAttempts + " to " + state.nodeName(m.to));
            } catch (IOException e) {
                state.emitLog("Auto-retry failed: " + e.getMessage());
            }
        }, delay, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * 1.29.8: hands the radio our copy of a node's contact card (name and public key) with the admin add_contact
     * message, as the official apps do before every DM. The radio keeps a much smaller node list than we do and drops
     * nodes it hasn't heard lately; without the key it refuses the DM with PKI_SEND_FAIL_PUBLIC_KEY, and its firmware
     * never falls back to sending a DM on the channel key. The radio marks a contact added this way as a favourite so it
     * isn't dropped again. Returns false if we don't have the node's key either.
     */
    private boolean shareContact(int node) {
        NodeEntry n = state.node(node);
        if (n == null || n.publicKey.length != 32) return false;
        User.Builder u = User.newBuilder().setId(String.format("!%08x", node)).setLongName(n.longName == null ? "" : n.longName)
                .setShortName(n.shortName == null ? "" : n.shortName).setPublicKey(ByteString.copyFrom(n.publicKey));
        try { if (n.hwModel != null && !n.hwModel.isEmpty()) u.setHwModel(HardwareModel.valueOf(n.hwModel)); } catch (IllegalArgumentException ignored) { }
        try {
            sendAdmin(AdminMessage.newBuilder().setAddContact(SharedContact.newBuilder().setNodeNum(node).setUser(u)), false);
            return true;
        } catch (IOException e) { state.emitLog("Couldn't give the radio the contact for " + state.nodeName(node) + ": " + e.getMessage()); return false; }
    }

    /** The radio refused a DM for want of the node's key: give it the contact card and send the DM again, once. */
    private void resendAfterContact(ChatMessage m) {
        if (!isConnected()) return;
        m.noPki = true;   // handled once; the updates below must not trigger this again
        boolean shared = shareContact(m.to);
        m.statusDetail = "PKI_SEND_FAIL_PUBLIC_KEY – " + (shared ? "radio didn't have the key; gave it the contact and resent" : "we don't have this node's key either");
        state.updateMessage(m);
        if (!shared) {
            state.emitLog("Can't DM " + state.nodeName(m.to) + ": neither the radio nor Mesh Console has its public key – asked it for its node info");
            try { requestNodeInfo(m.to, false); } catch (IOException ignored) { }
            return;
        }
        state.emitLog("Radio had no public key for " + state.nodeName(m.to) + " – gave it the contact from Mesh Console's node list and resent");
        retryTimer.schedule(() -> {
            try {
                ChatMessage r = sendText(m.text, m.to, m.channel, m.replyId, m.emoji);
                r.attempt = m.attempt; r.noRetry = m.noRetry; r.noPki = true;
            } catch (IOException e) { state.emitLog("Resend failed: " + e.getMessage()); }
        }, 2, java.util.concurrent.TimeUnit.SECONDS);
    }

    public MeshState state() { return state; }

    private volatile boolean traceFrames;
    private volatile Capture capture;
    private final java.nio.file.Path sessionLog = meshconsole.DataDir.file("sessions.log");
    private long connectedAt;

    public void startCapture(java.nio.file.Path p) throws IOException { stopCapture(); capture = new Capture(p); state.emitLog("Recording packets to " + p); }
    public void stopCapture() { Capture c = capture; capture = null; if (c != null) { c.close(); state.emitLog("Capture stopped: " + c.frames() + " frames in " + c.path()); } }
    public boolean isCapturing() { return capture != null; }
    public long captureFrames() { Capture c = capture; return c == null ? 0 : c.frames(); }

    /** Replays a capture file into the state as if it came from the radio (disconnects first). */
    public long replay(java.nio.file.Path p, double speed, java.util.function.BooleanSupplier cancelled) throws IOException {
        disconnect();
        state.resetForConnect();
        state.emitLog("Replaying " + p + (speed == 0 ? " (fast)" : " at " + speed + "×"));
        connListener.onConnectionChanged(true, "replay " + p.getFileName());
        try {
            return Capture.replay(p, speed, state::handle, cancelled);
        } finally {
            connListener.onConnectionChanged(false, "");
            state.emitLog("Replay finished");
        }
    }

    private void session(String line) {
        try {
            java.nio.file.Files.writeString(sessionLog, java.time.ZonedDateTime.now().format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME) + "  " + line + "\n",
                    java.nio.charset.StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ignored) { }
    }
    public void setTraceFrames(boolean on) { traceFrames = on; MeshSerial s = serial; if (s != null) s.traceFrames = on; }

    public void setConnectionListener(ConnectionListener l) { connListener = l; }

    public boolean isConnected() { return serial != null; }

    public synchronized void connect(SerialPort port) throws IOException {
        tcpLink = false;
        disconnect();
        state.resetForConnect();
        serial = new MeshSerial(port, this);
        serial.traceFrames = traceFrames;
        serial.start(rnd.nextInt(Integer.MAX_VALUE) + 1);
        state.emitLog("Opened " + port.getSystemPortName() + ", requesting config…");
        connectedAt = System.currentTimeMillis();
        session("connect serial " + port.getSystemPortName() + " (" + port.getDescriptivePortName() + ")");
        connListener.onConnectionChanged(true, port.getSystemPortName());
    }

    /** Connect over arbitrary streams (tests, bridges). */
    public synchronized void connectStreams(java.io.InputStream in, java.io.OutputStream out, String name, Runnable onClose) {
        disconnect();
        tcpLink = false;
        state.resetForConnect();
        serial = new MeshSerial(in, out, this, onClose);
        serial.traceFrames = traceFrames;
        serial.start(rnd.nextInt(Integer.MAX_VALUE) + 1);
        connListener.onConnectionChanged(true, name);
    }

    /** Same protocol over TCP (port 4403) for WiFi/Ethernet nodes, or a serial→TCP bridge. */
    public synchronized void connectTcp(String host, int port) throws IOException {
        disconnect();
        state.resetForConnect();
        Socket sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), 5000);
        sock.setTcpNoDelay(true);
        sock.setKeepAlive(true);
        serial = new MeshSerial(sock.getInputStream(), sock.getOutputStream(), this, () -> {
            try { sock.close(); } catch (IOException ignored) { }
        });
        serial.traceFrames = traceFrames;
        serial.start(rnd.nextInt(Integer.MAX_VALUE) + 1);
        state.emitLog("Connected to " + host + ":" + port + ", requesting config…");
        connectedAt = System.currentTimeMillis();
        lastRx = connectedAt; tcpLink = true; startSilenceWatch();
        armConfigWatchdog(host, port, connectedAt);
        session("connect tcp " + host + ":" + port);
        connListener.onConnectionChanged(true, host + ":" + port);
    }

    /**
     * 1.26.4: a WiFi radio (Station G2/G3…) accepts one TCP client; after Mesh Console restarts (e.g. a nightly update)
     * it can still be holding the old, dead connection and never send its settings to the new one. If the config
     * hasn't arrived within 90 s, drop the connection and try again – every 2 minutes until it answers.
     */
    private void armConfigWatchdog(String host, int port, long session) {
        retryTimer.schedule(() -> {
            synchronized (this) {
                if (serial == null || connectedAt != session || state.configComplete()) return;
                state.emitLog("Radio at " + host + " connected but sent no settings in " + Long.getLong("meshconsole.configTimeoutSec", 90) + " s (probably still holding an old connection) – reconnecting");
                disconnect("config timeout");
            }
            retryTimer.schedule(() -> reconnectTcp(host, port, 1), 5, java.util.concurrent.TimeUnit.SECONDS);
        }, Long.getLong("meshconsole.configTimeoutSec", 90), java.util.concurrent.TimeUnit.SECONDS);
    }
    private void reconnectTcp(String host, int port, int attempt) {
        synchronized (this) { if (serial != null) return; }          // something else reconnected in the meantime
        try { connectTcp(host, port); }
        catch (IOException e) {
            state.emitLog("Reconnect to " + host + " failed (" + e.getMessage() + ") – trying again in 2 min (attempt " + attempt + ")");
            retryTimer.schedule(() -> reconnectTcp(host, port, attempt + 1), 120, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    public void disconnect() { disconnect("Disconnect button"); }

    /** Records WHO asked for the disconnect (button, window close, firmware dialog, reconnect…) so the logs are never ambiguous. */
    public synchronized void disconnect(String reason) {
        if (serial != null) {
            MeshSerial s = serial;
            serial = null;
            s.close();
            String caller = "";
            for (StackTraceElement el : Thread.currentThread().getStackTrace()) if (el.getClassName().startsWith("meshconsole.ui.")) { caller = " [" + el.getClassName().substring(el.getClassName().lastIndexOf('.') + 1) + "." + el.getMethodName() + "]"; break; }
            state.emitLog("Disconnected (" + reason + caller + ")");
            session("disconnect by " + reason + caller + " after " + (System.currentTimeMillis() - connectedAt) / 1000 + " s");
            saveDbQuietly();
            connListener.onConnectionChanged(false, "");
        }
    }

    private int newPacketId() {
        int id;
        do { id = rnd.nextInt(); } while (id == 0);
        return id;
    }

    private int hopLimit() {
        var lora = state.lora();
        return lora != null && lora.getHopLimit() > 0 ? lora.getHopLimit() : 3;
    }

    /** 1.29.23: hop limit for a packet to one node. A node further away than the radio's hop limit (e.g. a message that
     *  reached us after 5 hops when ours is 3) could never get our reply, so that packet goes out with its last known
     *  distance + 1, at most 7. The radio's own setting is unchanged; broadcasts keep it. */
    int hopsFor(int to) {
        int hops = hopLimit();
        if (to == 0 || to == -1) return hops;
        NodeEntry n = state.node(to);
        if (n != null && n.hopsAway >= hops) hops = Math.min(7, n.hopsAway + 1);
        return hops;
    }

    /** Sends a text message; returns the ChatMessage tracked for ack/nak updates. */
    public ChatMessage sendText(String text, int to, int channel) throws IOException { return sendText(text, to, channel, 0, false); }

    /** Automated reply (BBS, MeshNet): one transmission, no auto-retry. */
    public ChatMessage sendOnce(String text, int to, int channel) throws IOException { ChatMessage m = sendText(text, to, channel, 0, false); m.noRetry = true; return m; }

    /** replyTo = packet id of the message being replied to / reacted to (0 = none); emoji = true marks it as a reaction. */
    public ChatMessage sendText(String text, int to, int channel, int replyTo, boolean emoji) throws IOException {
        ChatMessage m = new ChatMessage();
        m.replyId = replyTo;
        m.emoji = emoji;
        m.time = System.currentTimeMillis();
        m.from = state.myNodeNum();
        m.to = to;
        m.channel = channel;
        m.text = text;
        m.outgoing = true;
        m.packetId = newPacketId();
        m.status = ChatMessage.Status.QUEUED;
        m.statusDetail = "queued";
        m.airtimeMs = (int) Math.round(Airtime.millis(16 + text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 6, state.lora()));
        state.addOutgoing(m);
        requireSerial();
        sender.submit(() -> {
            try {
                transmit(m);
            } catch (IOException e) {
                m.status = ChatMessage.Status.FAILED;
                m.statusDetail = e.getMessage();
                state.updateMessage(m);
                state.emitLog("Send failed: " + e.getMessage());
            }
        });
        return m;
    }

    /** Re-sends the same text to the same destination with a fresh packet id. */
    public ChatMessage resend(ChatMessage original) throws IOException {
        return sendText(original.text, original.to, original.channel);
    }

    private void transmit(ChatMessage m) throws IOException {
        MeshSerial s = requireSerial();
        Data.Builder db = Data.newBuilder()
                .setPortnum(PortNum.TEXT_MESSAGE_APP)
                .setPayload(ByteString.copyFromUtf8(m.text));
        if (m.replyId != 0) db.setReplyId(m.replyId);
        if (m.emoji) db.setEmoji(1);
        Data data = db.build();
        MeshPacket.Builder pkt = MeshPacket.newBuilder()
                .setTo(m.to)
                .setChannel(m.channel)
                .setId(m.packetId)
                .setWantAck(true)
                .setHopLimit(m.isBroadcast() ? hopLimit() : hopsFor(m.to))
                .setDecoded(data);
        if (!m.isBroadcast()) {
            NodeEntry dest = state.node(m.to);
            // Direct messages to nodes that advertise a public key use PKI, like the official apps.
            if (dest != null && dest.publicKey.length > 0 && m.channel == 0) {
                pkt.setPkiEncrypted(true);
                shareContact(m.to);   // 1.29.8: make sure the radio holds the key (it forgets nodes we still know)
            }
        }
        if (state.verbose()) state.emitLog(String.format("[tx] text id=%08x → %s ch=%d %d B%s", m.packetId, state.nodeName(m.to), m.channel, m.text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, pkt.getPkiEncrypted() ? " pki" : ""));
        s.send(ToRadio.newBuilder().setPacket(pkt.build()).build());
    }

    /** Asks the mesh for the route to a node; result arrives via MeshState.Listener.onTraceroute. */
    public void traceroute(int to) throws IOException {
        MeshSerial s = requireSerial();
        sender.submit(() -> { try { tracerouteNow(s, to); } catch (IOException e) { state.emitLog("Traceroute send failed: " + e.getMessage()); } });
    }

    private void tracerouteNow(MeshSerial s, int to) throws IOException {
        Data data = Data.newBuilder()
                .setPortnum(PortNum.TRACEROUTE_APP)
                .setPayload(RouteDiscovery.newBuilder().build().toByteString())
                .setWantResponse(true)
                .build();
        // 1.29.21: a traceroute to a node further away than our hop limit can never arrive, so it goes out with enough
        // hops to reach it (its last known distance + 1, at most 7). Only this one packet; the radio's setting is unchanged.
        NodeEntry n = state.node(to);
        int hops = hopsFor(to);
        MeshPacket pkt = MeshPacket.newBuilder()
                .setTo(to).setChannel(0).setId(newPacketId())
                .setWantAck(true).setHopLimit(hops).setDecoded(data).build();
        long sent = System.currentTimeMillis();
        s.send(ToRadio.newBuilder().setPacket(pkt).build());
        state.emitLog("Traceroute sent to " + state.nodeName(to) + (n != null && n.hopsAway > 0 ? " (" + n.hopsAway + " hops away, sent with " + hops + ")" : "") + " – the answer can take up to a minute");
        retryTimer.schedule(() -> {
            Long got = state.traceAnswered.get(to);
            if (got == null || got < sent)
                state.emitLog("Traceroute to " + state.nodeName(to) + ": no answer after 90 s. It may be out of range, asleep, or its reply got lost on a busy mesh; "
                        + "the radio also ignores traceroutes sent less than 30 s apart.");
        }, 90, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * 1.29.12: sends our own position to one node and asks for theirs back – the official apps' "exchange position".
     * Positions aren't sent with PKI by the firmware, so anyone on the channel could read it; the radio still rounds it
     * to the channel's position-precision setting. Returns false if we don't have a position to send.
     */
    public boolean sendPositionTo(int to) throws IOException {
        NodeEntry me = state.myNode();
        if (me == null || !me.hasPosition || (me.lat == 0 && me.lon == 0)) return false;
        MeshSerial s = requireSerial();
        Position.Builder pb = Position.newBuilder().setLatitudeI((int) Math.round(me.lat * 1e7)).setLongitudeI((int) Math.round(me.lon * 1e7))
                .setTime((int) (System.currentTimeMillis() / 1000));
        if (me.altitude != 0) pb.setAltitude(me.altitude);
        Data data = Data.newBuilder().setPortnum(PortNum.POSITION_APP).setPayload(pb.build().toByteString()).setWantResponse(true).build();
        MeshPacket pkt = MeshPacket.newBuilder().setTo(to).setChannel(0).setId(newPacketId())
                .setWantAck(true).setHopLimit(hopsFor(to)).setDecoded(data).build();
        sender.submit(() -> {
            try { s.send(ToRadio.newBuilder().setPacket(pkt).build()); state.emitLog("Position sent to " + state.nodeName(to) + " (and asked for theirs)"); }
            catch (IOException e) { state.emitLog("Position send failed: " + e.getMessage()); }
        });
        return true;
    }

    /** Asks a node to send its position (want_response on POSITION_APP). */
    public void requestPosition(int to) throws IOException {
        MeshSerial s = requireSerial();
        sender.submit(() -> { try { requestPositionNow(s, to); } catch (IOException e) { state.emitLog("Position request failed: " + e.getMessage()); } });
    }

    private void requestPositionNow(MeshSerial s, int to) throws IOException {
        Data data = Data.newBuilder()
                .setPortnum(PortNum.POSITION_APP)
                .setPayload(Position.newBuilder().build().toByteString())
                .setWantResponse(true)
                .build();
        MeshPacket pkt = MeshPacket.newBuilder()
                .setTo(to).setChannel(0).setId(newPacketId())
                .setWantAck(true).setHopLimit(hopsFor(to)).setDecoded(data).build();
        s.send(ToRadio.newBuilder().setPacket(pkt).build());
        state.emitLog("Position request sent to " + state.nodeName(to));
    }

    // ---- admin / configuration --------------------------------------------

    /** Sends an AdminMessage to our own radio, attaching the current session passkey. */
    public void sendAdmin(AdminMessage.Builder msg, boolean wantResponse) throws IOException {
        MeshSerial s = requireSerial();
        if (!state.sessionPasskey().isEmpty()) msg.setSessionPasskey(state.sessionPasskey());
        Data data = Data.newBuilder()
                .setPortnum(PortNum.ADMIN_APP)
                .setPayload(msg.build().toByteString())
                .setWantResponse(wantResponse)
                .build();
        MeshPacket pkt = MeshPacket.newBuilder()
                .setTo(state.myNodeNum()).setChannel(0).setId(newPacketId())
                .setWantAck(false).setHopLimit(0).setDecoded(data)
                .setPriority(MeshPacket.Priority.RELIABLE).build();
        if (state.verbose()) state.emitLog("[tx] admin " + msg.getPayloadVariantCase() + (wantResponse ? " (want_response)" : ""));
        s.send(ToRadio.newBuilder().setPacket(pkt).build());
    }

    /**
     * The firmware only accepts state-changing admin messages that carry a fresh session
     * passkey; any "get" response hands one out. Call before a set.
     */
    public void ensureSessionKey() throws IOException {
        if (state.sessionPasskeyAgeMs() < 240_000) return;
        sendAdmin(AdminMessage.newBuilder().setGetDeviceMetadataRequest(true), true);
        long deadline = System.currentTimeMillis() + 5000;
        while (state.sessionPasskeyAgeMs() > 240_000 && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
        }
        if (state.sessionPasskeyAgeMs() > 240_000) throw new IOException("Radio did not answer the admin session request");
    }

    public void setOwner(String longName, String shortName) throws IOException {
        adminLog("set_owner " + longName + " / " + shortName, null, null);
        ensureSessionKey();
        User u = User.newBuilder().setLongName(longName).setShortName(shortName).build();
        sendAdmin(AdminMessage.newBuilder().setSetOwner(u), false);
        state.emitLog("Owner set to " + longName + " / " + shortName);
    }

    private void adminLog(String what, com.google.protobuf.Message before, com.google.protobuf.Message after) {
        StringBuilder diff = new StringBuilder();
        if (before != null && after != null) {
            for (com.google.protobuf.Descriptors.FieldDescriptor fd : after.getDescriptorForType().getFields()) {
                Object a = before.getField(fd), b = after.getField(fd);
                if (!String.valueOf(a).equals(String.valueOf(b))) diff.append(fd.getName()).append(": ").append(a).append(" -> ").append(b).append("; ");
            }
        }
        String line = java.time.ZonedDateTime.now().format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME) + "  " + String.format("!%08x", state.myNodeNum()) + "  " + what + (diff.length() == 0 ? "" : "  " + diff.toString().trim().replace("\n", " ")) + "\n";
        try { java.nio.file.Files.writeString(meshconsole.DataDir.file("admin_log.txt"), line, java.nio.charset.StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); } catch (IOException ignored) { }
        if (diff.length() > 0) state.emitLog("Changed " + what + ": " + diff.toString().trim());
    }

    public void setConfig(Config c) throws IOException {
        Config before = state.config(c.getPayloadVariantCase());
        com.google.protobuf.Descriptors.FieldDescriptor fd = c.getDescriptorForType().findFieldByName(c.getPayloadVariantCase().name().toLowerCase());
        adminLog("set_config " + c.getPayloadVariantCase().name().toLowerCase(), before == null || fd == null ? null : (com.google.protobuf.Message) before.getField(fd), fd == null ? null : (com.google.protobuf.Message) c.getField(fd));
        ensureSessionKey();
        sendAdmin(AdminMessage.newBuilder().setBeginEditSettings(true), false);
        sendAdmin(AdminMessage.newBuilder().setSetConfig(c), false);
        sendAdmin(AdminMessage.newBuilder().setCommitEditSettings(true), false);
        state.storeConfig(c);
        state.emitLog("Config " + c.getPayloadVariantCase() + " written (radio may reboot to apply it)" + (c.hasLora() ? ": " + MeshState.loraSummary(c.getLora()) : ""));
    }

    // ---- Remote Hardware: drive GPIO pins on the connected radio (Station G3 PA level / LNA with the jumpers removed) ----
    /** Enables the Remote Hardware module on this radio with undefined-pin access, so GPIO writes are accepted. Reboots the radio. */
    public void enableRemoteHardware() throws IOException {
        ModuleConfig.RemoteHardwareConfig rh = ModuleConfig.RemoteHardwareConfig.newBuilder().setEnabled(true).setAllowUndefinedPinAccess(true).build();
        setModuleConfig(ModuleConfig.newBuilder().setRemoteHardware(rh).build());
    }

    /** Sets the given GPIO pins (mask bit n = GPIO n) high (value bit set) or low on the connected radio. Needs the Remote Hardware module enabled. */
    public void writeGpio(long mask, long value) throws IOException {
        org.meshtastic.proto.RemoteHardware.HardwareMessage hm = org.meshtastic.proto.RemoteHardware.HardwareMessage.newBuilder()
                .setType(org.meshtastic.proto.RemoteHardware.HardwareMessage.Type.WRITE_GPIOS).setGpioMask(mask).setGpioValue(value).build();
        Data d = Data.newBuilder().setPortnum(PortNum.REMOTE_HARDWARE_APP).setPayload(hm.toByteString()).build();
        sendTo(state.myNodeNum(), d, false, String.format("GPIO write: mask 0x%x value 0x%x", mask, value));
    }

    /** Asks the radio for the state of the given GPIO pins; the reply arrives as a REMOTE_HARDWARE_APP packet (READ_GPIOS_REPLY), logged by MeshState. */
    public void readGpio(long mask) throws IOException {
        org.meshtastic.proto.RemoteHardware.HardwareMessage hm = org.meshtastic.proto.RemoteHardware.HardwareMessage.newBuilder()
                .setType(org.meshtastic.proto.RemoteHardware.HardwareMessage.Type.READ_GPIOS).setGpioMask(mask).build();
        Data d = Data.newBuilder().setPortnum(PortNum.REMOTE_HARDWARE_APP).setPayload(hm.toByteString()).setWantResponse(true).build();
        sendTo(state.myNodeNum(), d, false, String.format("GPIO read requested: mask 0x%x", mask));
    }

    public void setModuleConfig(ModuleConfig c) throws IOException {
        ModuleConfig before = state.moduleConfig(c.getPayloadVariantCase());
        com.google.protobuf.Descriptors.FieldDescriptor fd = c.getDescriptorForType().findFieldByName(c.getPayloadVariantCase().name().toLowerCase());
        adminLog("set_module_config " + c.getPayloadVariantCase().name().toLowerCase(), before == null || fd == null ? null : (com.google.protobuf.Message) before.getField(fd), fd == null ? null : (com.google.protobuf.Message) c.getField(fd));
        ensureSessionKey();
        sendAdmin(AdminMessage.newBuilder().setBeginEditSettings(true), false);
        sendAdmin(AdminMessage.newBuilder().setSetModuleConfig(c), false);
        sendAdmin(AdminMessage.newBuilder().setCommitEditSettings(true), false);
        state.storeModuleConfig(c);
        state.emitLog("Module config " + c.getPayloadVariantCase() + " written");
    }

    public void setChannel(Channel c) throws IOException {
        Channel before = null;
        for (Channel x : state.allChannels()) if (x.getIndex() == c.getIndex()) before = x;
        adminLog("set_channel " + c.getIndex(), before, c);
        ensureSessionKey();
        sendAdmin(AdminMessage.newBuilder().setBeginEditSettings(true), false);
        sendAdmin(AdminMessage.newBuilder().setSetChannel(c), false);
        sendAdmin(AdminMessage.newBuilder().setCommitEditSettings(true), false);
        state.storeChannel(c);
        state.emitLog("Channel " + c.getIndex() + " written");
    }

    /** Stores a fixed position on the radio (also enables position.fixed_position). */
    public void setFixedPosition(double lat, double lon, int altitudeM) throws IOException {
        adminLog(String.format("set_fixed_position %.5f %.5f %d", lat, lon, altitudeM), null, null);
        ensureSessionKey();
        Position pos = Position.newBuilder()
                .setLatitudeI((int) Math.round(lat * 1e7)).setLongitudeI((int) Math.round(lon * 1e7))
                .setAltitude(altitudeM).setTime((int) (System.currentTimeMillis() / 1000))
                .setLocationSource(Position.LocSource.LOC_MANUAL).build();
        sendAdmin(AdminMessage.newBuilder().setSetFixedPosition(pos), false);
        NodeEntry me = state.myNode();
        if (me != null) { me.lat = lat; me.lon = lon; me.altitude = altitudeM; me.hasPosition = true; }
        state.emitLog(String.format("Fixed position set to %.5f, %.5f (%d m)", lat, lon, altitudeM));
        state.notifyNodesChanged();
    }

    public void removeFixedPosition() throws IOException {
        adminLog("remove_fixed_position", null, null);
        ensureSessionKey();
        sendAdmin(AdminMessage.newBuilder().setRemoveFixedPosition(true), false);
        state.emitLog("Fixed position removed (radio will use GPS if it has one)");
    }

    /** Marks/unmarks a node as favourite on the radio itself (matches the phone app's star). */
    public void setFavoriteOnRadio(int node, boolean fav) throws IOException {
        adminLog((fav ? "set_favorite_node " : "remove_favorite_node ") + String.format("!%08x", node), null, null);
        ensureSessionKey();
        sendAdmin(fav ? AdminMessage.newBuilder().setSetFavoriteNode(node) : AdminMessage.newBuilder().setRemoveFavoriteNode(node), false);
        NodeEntry n = state.node(node); if (n != null) n.isFavorite = fav;
        state.notifyNodesChanged();
        state.emitLog((fav ? "Favourited " : "Unfavourited ") + state.nodeName(node) + " on the radio");
    }

    /** Asks the connected radio (or another node) for fresh device metrics and local statistics. */
    public void requestStats(int node) throws IOException {
        org.meshtastic.proto.TelemetryProtos.Telemetry dm = org.meshtastic.proto.TelemetryProtos.Telemetry.newBuilder().setDeviceMetrics(org.meshtastic.proto.TelemetryProtos.DeviceMetrics.newBuilder()).build();
        org.meshtastic.proto.TelemetryProtos.Telemetry ls = org.meshtastic.proto.TelemetryProtos.Telemetry.newBuilder().setLocalStats(org.meshtastic.proto.TelemetryProtos.LocalStats.newBuilder()).build();
        sendTo(node, Data.newBuilder().setPortnum(PortNum.TELEMETRY_APP).setPayload(dm.toByteString()).setWantResponse(true).build(), false, null);
        sendTo(node, Data.newBuilder().setPortnum(PortNum.TELEMETRY_APP).setPayload(ls.toByteString()).setWantResponse(true).build(), false, null);
        if (node == state.myNodeNum()) state.emitLog("Stats refresh requested"); else state.emitLog("Stats requested from " + state.nodeName(node));
    }

    /** Sets the radio's clock from this PC (radios without GPS/phone/NTP otherwise drift or start from their build date). */
    public void setRadioTime() throws IOException {
        int now = (int) (System.currentTimeMillis() / 1000);
        sendAdmin(AdminMessage.newBuilder().setSetTimeOnly(now), false);
        state.emitLog("Radio clock set from PC");
    }

    public void reboot(int seconds) throws IOException {
        adminLog("reboot", null, null);
        ensureSessionKey();
        sendAdmin(AdminMessage.newBuilder().setRebootSeconds(seconds), false);
        state.emitLog("Reboot requested in " + seconds + " s");
    }

    /** Forwards a message received from the MQTT broker into the radio (client-proxy mode). */
    public void sendMqttProxy(MqttClientProxyMessage m) throws IOException {
        MeshSerial s = requireSerial();
        sender.submit(() -> { try { s.send(ToRadio.newBuilder().setMqttClientProxyMessage(m).build()); } catch (IOException e) { state.emitLog("MQTT forward to radio failed: " + e.getMessage()); } });
    }

    // ---- requests to other nodes ------------------------------------------

    private long lastSendFailLog;
    private void sendTo(int to, Data data, boolean wantAck, String logLine) throws IOException {
        MeshSerial s = requireSerial();
        MeshPacket pkt = MeshPacket.newBuilder()
                .setTo(to).setChannel(0).setId(newPacketId())
                .setWantAck(wantAck).setHopLimit(hopsFor(to)).setDecoded(data).build();
        sender.submit(() -> {
            try { s.send(ToRadio.newBuilder().setPacket(pkt).build()); if (logLine != null) state.emitLog(logLine); }
            catch (IOException e) { if (System.currentTimeMillis() - lastSendFailLog > 10_000) { state.emitLog("Send failed: " + e.getMessage()); lastSendFailLog = System.currentTimeMillis(); } }
        });
    }

    /** Asks a node to (re)send its user info: name, hardware, role, public key. */
    public void requestNodeInfo(int to) throws IOException { requestNodeInfo(to, false); }

    /** auto = from the unnamed-node queue: no delivery ack (saves airtime) and a quieter log line. */
    public void requestNodeInfo(int to, boolean auto) throws IOException {
        NodeEntry me = state.myNode();
        User.Builder u = User.newBuilder().setId(String.format("!%08x", state.myNodeNum()));
        if (me != null) {
            u.setLongName(me.longName).setShortName(me.shortName);
            try { u.setHwModel(org.meshtastic.proto.MeshProtos.HardwareModel.valueOf(me.hwModel)); } catch (IllegalArgumentException ignored) { }
            if (me.publicKey.length > 0) u.setPublicKey(com.google.protobuf.ByteString.copyFrom(me.publicKey));   // the other node needs this for PKI DMs
        }
        Data d = Data.newBuilder().setPortnum(PortNum.NODEINFO_APP).setPayload(u.build().toByteString()).setWantResponse(true).build();
        if (auto) sendTo(to, d, false, "Asked " + state.nodeName(to) + " (no name yet) for its node info");
        else sendTo(to, d, true, "Node info (with our public key) sent to " + state.nodeName(to) + " – its reply can take up to a minute");
    }

    /** Admin message to another node (needs our public key in its admin list, or the legacy admin channel). */
    public void sendAdminTo(int node, AdminMessage.Builder msg, boolean wantResponse) throws IOException {
        if (node == state.myNodeNum()) { sendAdmin(msg, wantResponse); return; }
        com.google.protobuf.ByteString key = state.remotePasskey(node);
        if (!key.isEmpty()) msg.setSessionPasskey(key);
        Data d = Data.newBuilder().setPortnum(PortNum.ADMIN_APP).setPayload(msg.build().toByteString()).setWantResponse(wantResponse).build();
        NodeEntry dest = state.node(node);
        MeshSerial s = requireSerial();
        MeshPacket.Builder pkt = MeshPacket.newBuilder().setTo(node).setChannel(0).setId(newPacketId()).setWantAck(true).setHopLimit(hopsFor(node)).setDecoded(d).setPriority(MeshPacket.Priority.RELIABLE);
        if (dest != null && dest.publicKey.length > 0) pkt.setPkiEncrypted(true);
        MeshPacket built = pkt.build();
        sender.submit(() -> { try { s.send(ToRadio.newBuilder().setPacket(built).build()); } catch (IOException e) { state.emitLog("Remote admin send failed: " + e.getMessage()); } });
        if (state.verbose()) state.emitLog("[tx] admin " + msg.getPayloadVariantCase() + " → " + state.nodeName(node));
    }

    /** Fetches one config section from a remote node (answer lands in state.remoteConfig). */
    public void requestRemoteConfig(int node, AdminMessage.ConfigType type) throws IOException {
        sendAdminTo(node, AdminMessage.newBuilder().setGetConfigRequest(type), true);
    }
    public void requestRemoteModuleConfig(int node, AdminMessage.ModuleConfigType type) throws IOException {
        sendAdminTo(node, AdminMessage.newBuilder().setGetModuleConfigRequest(type), true);
    }

    /** Writes a config section to a remote node; needs a passkey from a previous get on that node. */
    public void setRemoteConfig(int node, Config c) throws IOException {
        if (state.remotePasskey(node).isEmpty()) throw new IOException("Read a section from " + state.nodeName(node) + " first (that returns the session key the node requires for writes)");
        adminLog("remote " + String.format("!%08x", node) + " set_config " + c.getPayloadVariantCase().name().toLowerCase(), null, null);
        sendAdminTo(node, AdminMessage.newBuilder().setBeginEditSettings(true), false);
        sendAdminTo(node, AdminMessage.newBuilder().setSetConfig(c), false);
        sendAdminTo(node, AdminMessage.newBuilder().setCommitEditSettings(true), false);
        state.emitLog("Config " + c.getPayloadVariantCase() + " sent to " + state.nodeName(node) + " (it may reboot)");
    }
    public void setRemoteModuleConfig(int node, ModuleConfig c) throws IOException {
        if (state.remotePasskey(node).isEmpty()) throw new IOException("Read a section from " + state.nodeName(node) + " first (that returns the session key the node requires for writes)");
        adminLog("remote " + String.format("!%08x", node) + " set_module_config " + c.getPayloadVariantCase().name().toLowerCase(), null, null);
        sendAdminTo(node, AdminMessage.newBuilder().setBeginEditSettings(true), false);
        sendAdminTo(node, AdminMessage.newBuilder().setSetModuleConfig(c), false);
        sendAdminTo(node, AdminMessage.newBuilder().setCommitEditSettings(true), false);
        state.emitLog("Module config " + c.getPayloadVariantCase() + " sent to " + state.nodeName(node));
    }

    /** Asks a remote node for its metadata and LoRa config (it must trust us: admin key or shared admin channel). */
    public void requestRemoteInfo(int to) throws IOException {
        for (AdminMessage.Builder b : new AdminMessage.Builder[]{
                AdminMessage.newBuilder().setGetDeviceMetadataRequest(true),
                AdminMessage.newBuilder().setGetConfigRequest(AdminMessage.ConfigType.LORA_CONFIG)}) {
            Data d = Data.newBuilder().setPortnum(PortNum.ADMIN_APP).setPayload(b.build().toByteString()).setWantResponse(true).build();
            sendTo(to, d, true, null);
        }
        state.emitLog("Remote admin request sent to " + state.nodeName(to) + " (answers appear here; needs admin rights on that node)");
    }

    /** Asks a store-and-forward server node to replay the last windowMinutes of traffic. */
    public void requestStoreForwardHistory(int server, int windowMinutes) throws IOException {
        org.meshtastic.proto.StoreAndForwardProtos.StoreAndForward sf = org.meshtastic.proto.StoreAndForwardProtos.StoreAndForward.newBuilder()
                .setRr(org.meshtastic.proto.StoreAndForwardProtos.StoreAndForward.RequestResponse.CLIENT_HISTORY)
                .setHistory(org.meshtastic.proto.StoreAndForwardProtos.StoreAndForward.History.newBuilder().setWindow(windowMinutes).setLastRequest(0))
                .build();
        Data d = Data.newBuilder().setPortnum(PortNum.STORE_FORWARD_APP).setPayload(sf.toByteString()).setWantResponse(true).build();
        sendTo(server, d, true, "Store & forward history request (" + windowMinutes + " min) sent to " + state.nodeName(server));
    }

    /** Broadcasts a waypoint (map marker) to the mesh. */
    public void sendWaypoint(String name, String description, double lat, double lon, long expireEpochSec) throws IOException {
        int id = newPacketId() & 0x7FFFFFFF;
        Waypoint w = Waypoint.newBuilder().setId(id).setName(name).setDescription(description)
                .setLatitudeI((int) Math.round(lat * 1e7)).setLongitudeI((int) Math.round(lon * 1e7))
                .setExpire((int) expireEpochSec).build();
        Data d = Data.newBuilder().setPortnum(PortNum.WAYPOINT_APP).setPayload(w.toByteString()).build();
        sendTo(ChatMessage.BROADCAST, d, false, "Waypoint '" + name + "' sent");
        WaypointEntry e = new WaypointEntry();
        e.id = id; e.lat = lat; e.lon = lon; e.name = name; e.description = description; e.expire = expireEpochSec;
        e.from = state.myNodeNum(); e.received = System.currentTimeMillis();
        state.putWaypoint(e);
    }

    private MeshSerial requireSerial() throws IOException {
        MeshSerial s = serial;
        if (s == null) throw new IOException("Not connected");
        return s;
    }

    // ---- MeshSerial.Listener ---------------------------------------------

    private volatile long lastRx = System.currentTimeMillis();
    private volatile boolean silenceWatch;
    /**
     * 1.26.5: a WiFi radio that loses power doesn't close the TCP connection – it just goes quiet, and the computer
     * can take a quarter of an hour or more to notice. Your radios hear traffic every few seconds, so 10 minutes of
     * total silence on a TCP link means it's dead: report it lost, so the auto-reconnect takes over.
     */
    private void startSilenceWatch() {
        if (silenceWatch) return;
        silenceWatch = true;
        retryTimer.scheduleAtFixedRate(() -> {
            MeshSerial s;
            synchronized (this) { s = serial; }
            if (s == null || !tcpLink) return;
            long quiet = System.currentTimeMillis() - lastRx;
            if (quiet > Long.getLong("meshconsole.silenceMin", 10) * 60_000L)
                onDisconnected("nothing received from the radio for " + quiet / 60_000 + " min – link presumed dead");
        }, 60, 60, java.util.concurrent.TimeUnit.SECONDS);
    }
    private volatile boolean tcpLink;

    @Override
    public void onFromRadio(FromRadio fr) {
        lastRx = System.currentTimeMillis();
        Capture c = capture;
        if (c != null) c.write(fr);
        if (fr.hasConfigCompleteId()) session("config complete: node " + String.format("!%08x", state.myNodeNum()) + " " + state.nodeName(state.myNodeNum()) + ", firmware " + state.firmware() + ", " + state.nodes().size() + " nodes, lora " + MeshState.loraSummary(state.lora()));
        state.handle(fr);
    }

    public void saveDbQuietly() {
        try { state.saveNodeDb(); } catch (IOException e) { state.emitLog("Could not save nodes.json: " + e.getMessage()); }
    }

    private static final java.util.regex.Pattern ANSI = java.util.regex.Pattern.compile("\u001B\\[[0-9;]*[A-Za-z]");

    @Override
    public void onDebugText(String line) {
        // firmware debug output carries ANSI colour codes; drop them and the [serial] prefix noise
        String clean = ANSI.matcher(line).replaceAll("").trim();
        if (clean.isEmpty()) return;
        state.emitLog("[serial] " + clean);
    }

    @Override
    public void onDisconnected(String reason) {
        synchronized (this) {
            if (serial != null) {
                MeshSerial s = serial;
                serial = null;
                new Thread(s::close).start();
            }
        }
        state.emitLog("Connection lost: " + reason);
        session("connection lost (" + reason + ") after " + (System.currentTimeMillis() - connectedAt) / 1000 + " s");
        saveDbQuietly();
        connListener.onConnectionChanged(false, reason);
    }
}
