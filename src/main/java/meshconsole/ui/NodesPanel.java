package meshconsole.ui;

import meshconsole.mesh.MeshClient;
import meshconsole.mesh.MeshState;
import meshconsole.mesh.NodeEntry;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

class NodesPanel extends JPanel {
    /** Set by the main window: (node, mine) → add/remove on My radios. */
    java.util.function.BiConsumer<NodeEntry, Boolean> onMarkMine;
    private final Coalesce nodesCoalesce = new Coalesce(1000, NodesPanel.this::reload);
    private final MeshClient client;
    private final MeshState state;
    private final Model model = new Model();
    private final JTable table = new JTable(model);
    private final JTextArea results = new JTextArea(5, 40);
    private final JLabel dbInfo = new JLabel(" ");
    private IntConsumer onMessageNode = n -> { };
    private IntConsumer onShowOnMap = n -> { };

    private static final String[] COLS = {"Name", "Short", "ID", "Last heard", "Hops", "SNR", "RSSI", "Battery", "Distance", "Position", "Hardware",
            "Role", "Flags", "Pkts", "Direct %", "Avg RSSI", "Avg SNR", "First seen", "Last seen", "Sessions", "Airtime", "Neighbours"};

    private class Model extends AbstractTableModel {
        List<NodeEntry> rows = new ArrayList<>();
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }
        @Override public Object getValueAt(int r, int c) {
            NodeEntry n = rows.get(r);
            NodeEntry me = state.myNode();
            boolean isMe = n.num == state.myNodeNum();
            return switch (c) {
                case 0 -> (isMe ? "★ " : meshconsole.mesh.MeshState.isMine(n.num) ? "(mine) " : "") + n.displayName();
                case 1 -> n.shortName;
                case 2 -> n.idString();
                case 3 -> isMe ? "(this radio)" : Fmt.ago(n.lastHeardMillis());
                case 4 -> isMe ? "" : n.hopsAway < 0 ? "?" : n.hopsAway == 0 ? "direct" : String.valueOf(n.hopsAway);
                case 5 -> isMe || n.snr == 0 ? "" : String.format("%.1f dB", n.snr);
                case 6 -> isMe || n.rssi == 0 ? "" : n.rssi + " dBm";
                case 7 -> n.battery < 0 ? "" : n.battery > 100 ? "ext" : n.battery + "%";
                case 8 -> (me != null && me.hasPosition && n.hasPosition && !isMe)
                        ? Fmt.distance(Fmt.distanceM(me.lat, me.lon, n.lat, n.lon)) : "";
                case 9 -> n.hasPosition ? String.format("%.4f, %.4f", n.lat, n.lon) : "";
                case 10 -> n.hwModel;
                case 11 -> n.role.isEmpty() || n.role.equals("CLIENT") ? (n.role.isEmpty() ? "" : "client") : n.role.toLowerCase();
                case 12 -> (n.watched ? "👁 " : "") + (n.isFavorite ? "★" : "") + (n.isLicensed ? " ham" : "") + (n.isUnmessagable ? " no-msg" : "") + (n.viaMqtt ? " mqtt" : "") + (n.isIgnored ? " ignored" : "");
                case 13 -> isMe ? "" : String.valueOf(n.packetsSeen);
                case 14 -> isMe || n.directPercent() < 0 ? "" : n.directPercent() + "%";
                case 15 -> isMe || n.rssiCount == 0 ? "" : String.format("%.0f dBm", n.avgRssi());
                case 16 -> isMe || n.snrCount == 0 ? "" : String.format("%.1f dB", n.avgSnr());
                case 17 -> n.firstSeen == 0 ? "" : Fmt.time(n.firstSeen) + " (" + Fmt.ago(n.firstSeen) + ")";
                case 18 -> isMe || n.lastHeardMillis() == 0 ? "" : Fmt.time(n.lastHeardMillis());
                case 19 -> n.sessionsSeen == 0 ? "" : String.valueOf(n.sessionsSeen);
                case 20 -> n.airtimeMs == 0 ? "" : String.format("%.1f s", n.airtimeMs / 1000.0);
                case 21 -> n.neighbors.isEmpty() ? "" : String.valueOf(n.neighbors.size());
                default -> "";
            };
        }
    }

    NodesPanel(MeshClient client) {
        this.client = client;
        this.state = client.state();
        setLayout(new BorderLayout(6, 6));

        table.setFillsViewportHeight(true);
        table.setRowHeight(20);
        table.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mousePressed(java.awt.event.MouseEvent e) { if (e.isPopupTrigger()) popup(e); }
            @Override public void mouseReleased(java.awt.event.MouseEvent e) { if (e.isPopupTrigger()) popup(e); }
            @Override public void mouseClicked(java.awt.event.MouseEvent e) { if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) withSelected(n -> onMessageNode.accept(n.num)); }
        });
        javax.swing.table.TableRowSorter<Model> sorter = new javax.swing.table.TableRowSorter<>(model);
        sorter.setSortsOnUpdates(true);
        table.setRowSorter(sorter);
        // compare on the underlying values, not the display strings
        sorter.setComparator(0, java.util.Comparator.comparing((Object o) -> String.valueOf(o).replace("★ ", "").toLowerCase()));
        sorter.setComparator(1, java.util.Comparator.comparing((Object o) -> String.valueOf(o).toLowerCase()));
        sorter.setComparator(2, java.util.Comparator.comparing(String::valueOf));
        java.util.Comparator<Object> num = (a, b) -> Double.compare(parseNum(a), parseNum(b));
        for (int c : new int[]{3, 4, 5, 6, 7, 8, 13, 14, 15, 16, 19, 20, 21}) sorter.setComparator(c, num);
        sorter.setComparator(17, java.util.Comparator.comparing(String::valueOf));
        sorter.setComparator(18, java.util.Comparator.comparing(String::valueOf));
        int[] widths = {150, 45, 85, 80, 45, 60, 65, 55, 70, 140, 120, 60, 80, 40, 60, 70, 60, 150, 100, 55, 60, 60};
        table.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        DefaultTableCellRenderer ageRenderer = new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean foc, int row, int col) {
                Component c = super.getTableCellRendererComponent(t, v, sel, foc, row, col);
                int mrow = row < t.getRowCount() ? t.convertRowIndexToModel(row) : -1;
                if (!sel && mrow >= 0 && mrow < model.rows.size()) {
                    NodeEntry n = model.rows.get(mrow);
                    long age = System.currentTimeMillis() - n.lastHeardMillis();
                    if (col == 3) c.setForeground(age < 15 * 60_000 ? new Color(0, 130, 0) : age < 2 * 3600_000 ? new Color(180, 120, 0) : age < 24 * 3600_000 ? Color.GRAY : new Color(150, 90, 90));
                    else c.setForeground(n.fromDb ? Color.GRAY : Color.BLACK);
                    c.setFont(c.getFont().deriveFont(n.fromDb ? Font.ITALIC : Font.PLAIN));
                }
                return c;
            }
        };
        for (int i = 0; i < COLS.length; i++) table.getColumnModel().getColumn(i).setCellRenderer(ageRenderer);
        JScrollPane tableScroll = new JScrollPane(table, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        add(tableScroll, BorderLayout.CENTER);

        JPanel dbBar = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 2));
        dbBar.add(dbInfo);
        JButton save = new JButton("Save DB now");
        JButton reset = new JButton("Reset DB…");
        save.setToolTipText("The node database is saved automatically on disconnect and every 5 minutes; this saves it right now");
        reset.setToolTipText("Forget nodes that were only remembered from earlier sessions and zero all counters");
        save.addActionListener(e -> { try { state.saveNodeDb(); refreshDbInfo(); } catch (IOException ex) { error(ex); } });
        reset.addActionListener(e -> {
            if (JOptionPane.showConfirmDialog(this, "Delete nodes.json and forget nodes not heard in this session?\nCounters (packets, averages, first seen, sessions) are reset for all nodes.", "Reset node database", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
            try { state.resetNodeDb(); refreshDbInfo(); } catch (IOException ex) { error(ex); }
        });
        dbBar.add(save); dbBar.add(reset);
        // 1.29.4: ask unnamed nodes for their name, one a minute
        JCheckBox askNames = new JCheckBox("Ask unnamed nodes for their name", client.autoNodeInfo());
        askNames.setToolTipText("<html>Once a minute, sends a node-info request to the most recently heard node that has no name yet<br>"
                + "(heard over the air in the last hour, within the hop limit, asked at most once per session).<br>"
                + "Paused while the channel is more than 20% busy. Uses a little airtime: turn it on for one radio, not every window.</html>");
        askNames.addActionListener(e -> client.setAutoNodeInfo(askNames.isSelected()));
        JLabel askStatus = new JLabel();
        new javax.swing.Timer(5000, e -> askStatus.setText(client.autoNodeInfo() && !client.autoNodeInfoStatus().isEmpty() ? "(" + client.autoNodeInfoStatus() + ")" : "")).start();
        dbBar.add(askNames); dbBar.add(askStatus);
        // search: name, short name, node ID (with or without "!"), hardware or role – any column
        JTextField find = new JTextField(18);
        find.setToolTipText("Type part of a name, a node ID such as !33357952 or 33357952, hardware or role");
        find.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            void apply() {
                String q = find.getText().trim();
                if (q.startsWith("!")) q = q.substring(1);
                if (q.isEmpty()) { sorter.setRowFilter(null); return; }
                sorter.setRowFilter(RowFilter.regexFilter("(?i)" + java.util.regex.Pattern.quote(q)));
            }
            @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { apply(); }
            @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { apply(); }
            @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { apply(); }
        });
        dbBar.add(new JLabel("   Find:")); dbBar.add(find);
        add(dbBar, BorderLayout.NORTH);

        JPanel south = new JPanel(new BorderLayout(4, 4));
        JPanel buttons = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 2));
        JButton dm = new JButton("Message node");
        JButton tr = new JButton("Traceroute");
        JButton pos = new JButton("Request position");
        JButton sendPos = new JButton("Send my position");
        sendPos.setToolTipText("Sends your position to this node and asks for theirs (anyone on the channel can read positions)");
        JButton map = new JButton("Show on map");
        JButton info = new JButton("Request node info");
        JButton remote = new JButton("Remote info (admin)");
        JButton sf = new JButton("S&F history…");
        JButton watch = new JButton("Watch / unwatch"), fav = new JButton("★ Favourite on radio");
        watch.setToolTipText("Watch-list: alert when this node goes quiet for an hour or comes back");
        fav.setToolTipText("Toggle the favourite flag on the radio itself (the phone app shows the same star)");
        watch.addActionListener(e -> withSelected(n -> { n.watched = !n.watched; state.notifyNodesChanged(); state.emitLog((n.watched ? "Watching " : "Stopped watching ") + n.displayName()); }));
        fav.addActionListener(e -> withSelected(n -> { try { client.setFavoriteOnRadio(n.num, !n.isFavorite); } catch (IOException ex) { error(ex); } }));
        info.setToolTipText("Ask the node to resend its name, hardware, role and key");
        remote.setToolTipText("Ask the node for its firmware/metadata and LoRa config – only answered if it trusts this node (admin key)");
        sf.setToolTipText("Ask a store-and-forward server node to replay recent messages you missed");
        buttons.add(dm); buttons.add(tr); buttons.add(pos); buttons.add(sendPos); buttons.add(map); buttons.add(info); buttons.add(remote); buttons.add(sf); buttons.add(watch); buttons.add(fav);
        south.add(buttons, BorderLayout.NORTH);
        results.setEditable(false);
        results.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        results.setLineWrap(true);
        JScrollPane rs = new JScrollPane(results);
        rs.setBorder(BorderFactory.createTitledBorder("Traceroute / neighbor results"));
        south.add(rs, BorderLayout.CENTER);
        add(south, BorderLayout.SOUTH);

        dm.addActionListener(e -> withSelected(n -> onMessageNode.accept(n.num)));
        map.addActionListener(e -> withSelected(n -> onShowOnMap.accept(n.num)));
        tr.addActionListener(e -> withSelected(n -> {
            try { client.traceroute(n.num); } catch (IOException ex) { error(ex); }
        }));
        pos.addActionListener(e -> withSelected(n -> {
            try { client.requestPosition(n.num); } catch (IOException ex) { error(ex); }
        }));
        sendPos.addActionListener(e -> withSelected(this::sendMyPosition));
        info.addActionListener(e -> withSelected(n -> {
            try { client.requestNodeInfo(n.num); } catch (IOException ex) { error(ex); }
        }));
        remote.addActionListener(e -> withSelected(n -> {
            try { client.requestRemoteInfo(n.num); } catch (IOException ex) { error(ex); }
        }));
        sf.addActionListener(e -> withSelected(n -> {
            String w = JOptionPane.showInputDialog(this, "Replay messages from the last how many minutes?", "240");
            if (w == null) return;
            try { client.requestStoreForwardHistory(n.num, Integer.parseInt(w.trim())); }
            catch (NumberFormatException ex) { error(new IOException("Enter a number of minutes")); }
            catch (IOException ex) { error(ex); }
        }));

        state.addListener(new MeshState.Listener() {
            @Override public void onNodesChanged() { nodesCoalesce.request(); }
            @Override public void onTraceroute(String summary) {
                SwingUtilities.invokeLater(() -> results.append(Fmt.time(System.currentTimeMillis()) + "  " + summary + "\n"));
            }
            @Override public void onLog(String line) {
                if (line.startsWith("Neighbors of") || line.startsWith("Remote ") || line.startsWith("S&F ") || line.startsWith("Traceroute sent") || line.startsWith("Traceroute to "))
                    SwingUtilities.invokeLater(() -> results.append(Fmt.time(System.currentTimeMillis()) + "  " + line + "\n"));
            }
        });
    }

    void setOnMessageNode(IntConsumer c) { onMessageNode = c; }
    void setOnShowOnMap(IntConsumer c) { onShowOnMap = c; }
    IntConsumer onShowInList;

    /** Turns a display string like "-107 dBm", "3.2 dB", "12%", "1.4 km", "5 m ago", "direct", "?" into a sortable number. */
    private static double parseNum(Object o) {
        String s = String.valueOf(o).trim();
        if (s.isEmpty() || s.equals("?") || s.equals("(this radio)")) return Double.MAX_VALUE;
        if (s.equals("direct")) return 0;
        if (s.equals("ext")) return 101;
        if (s.equals("never")) return Double.MAX_VALUE;
        if (s.matches("\\d+[smhd]( \\d+[smh])?")) {   // Fmt.ago: "45s", "3m", "2h 10m", "1d 4h" -> seconds
            double total = 0;
            for (String part : s.split(" ")) {
                double v = Double.parseDouble(part.substring(0, part.length() - 1));
                switch (part.charAt(part.length() - 1)) { case 's' -> total += v; case 'm' -> total += v * 60; case 'h' -> total += v * 3600; case 'd' -> total += v * 86400; }
            }
            return total;
        }
        try { return Double.parseDouble(s.replaceAll("[^0-9.+-].*$", "")); } catch (NumberFormatException e) { return Double.MAX_VALUE; }
    }

    private void popup(java.awt.event.MouseEvent e) {
        int r = table.rowAtPoint(e.getPoint());
        if (r >= 0) table.setRowSelectionInterval(r, r);
        NodeEntry[] holder = new NodeEntry[1];
        withSelected(n -> holder[0] = n);
        NodeEntry n = holder[0];
        if (n == null) return;
        nodeMenu(n, false).show(table, e.getX(), e.getY());
    }

    /** Selects a node in the table (clearing the filter if it hides it) – used by the map's "Show in Nodes list". */
    void selectNode(int num) {
        for (int i = 0; i < model.rows.size(); i++) if (model.rows.get(i).num == num) {
            int vr = table.convertRowIndexToView(i);
            if (vr >= 0) { table.setRowSelectionInterval(vr, vr); table.scrollRectToVisible(table.getCellRect(vr, 0, true)); }
            return;
        }
    }

    /**
     * 1.29.15: the node's right-click menu, shared by the Nodes table and the map. fromMap swaps "Show on map" for
     * "Show in Nodes list".
     */
    JPopupMenu nodeMenu(NodeEntry n, boolean fromMap) {
        JPopupMenu m = new JPopupMenu();
        JMenuItem title = new JMenuItem(n.displayName() + "  " + n.idString()); title.setEnabled(false); m.add(title); m.addSeparator();
        JMenuItem dm = new JMenuItem("Send direct message…"); dm.addActionListener(a -> onMessageNode.accept(n.num)); m.add(dm);
        JMenuItem tr = new JMenuItem("Traceroute"); tr.addActionListener(a -> { try { client.traceroute(n.num); } catch (IOException ex) { error(ex); } }); m.add(tr);
        JMenuItem sp = new JMenuItem("Send my position"); sp.addActionListener(a -> sendMyPosition(n)); m.add(sp);
        JMenuItem info = new JMenuItem("Request node info"); info.addActionListener(a -> { try { client.requestNodeInfo(n.num); } catch (IOException ex) { error(ex); } }); m.add(info);
        JMenuItem rp = new JMenuItem("Request position"); rp.addActionListener(a -> { try { client.requestPosition(n.num); } catch (IOException ex) { error(ex); } }); m.add(rp);
        if (fromMap) { JMenuItem list = new JMenuItem("Show in Nodes list"); list.addActionListener(a -> { if (onShowInList != null) onShowInList.accept(n.num); }); m.add(list); }
        else { JMenuItem map = new JMenuItem("Show on map"); map.setEnabled(n.hasPosition); map.addActionListener(a -> onShowOnMap.accept(n.num)); m.add(map); }
        m.addSeparator();
        JMenuItem watch = new JMenuItem(n.watched ? "Stop watching" : "Watch (alert when lost / back)"); watch.addActionListener(a -> { n.watched = !n.watched; state.notifyNodesChanged(); }); m.add(watch);
        boolean mine = meshconsole.mesh.MeshState.isMine(n.num);
        JMenuItem mineItem = new JMenuItem(mine ? "Not one of my radios" : "This is one of my radios (exclude from stats)");
        mineItem.setToolTipText("Marks this node as yours in this instance: its packets are kept out of signal statistics, charts and analysis (View menu toggles the exclusion).");
        mineItem.addActionListener(a -> { if (onMarkMine != null) onMarkMine.accept(n, !mine); });
        m.add(mineItem);
        JMenuItem fav = new JMenuItem(n.isFavorite ? "★ Remove favourite on radio" : "★ Favourite on radio"); fav.addActionListener(a -> { try { client.setFavoriteOnRadio(n.num, !n.isFavorite); } catch (IOException ex) { error(ex); } }); m.add(fav);
        JMenuItem copy = new JMenuItem("Copy !id"); copy.addActionListener(a -> java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(n.idString()), null)); m.add(copy);
        if (n.hasPosition) { JMenuItem cc = new JMenuItem("Copy coordinates"); cc.addActionListener(a -> java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(String.format(java.util.Locale.ROOT, "%.6f, %.6f", n.lat, n.lon)), null)); m.add(cc); }
        return m;
    }

    private void withSelected(java.util.function.Consumer<NodeEntry> action) {
        int r = table.getSelectedRow();
        if (r >= 0) r = table.convertRowIndexToModel(r);
        if (r < 0 || r >= model.rows.size()) {
            JOptionPane.showMessageDialog(this, "Select a node first.", "No node selected", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        NodeEntry n = model.rows.get(r);
        if (n.num == state.myNodeNum()) {
            JOptionPane.showMessageDialog(this, "That's this radio.", "Own node", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        action.accept(n);
    }

    private void error(Exception ex) {
        JOptionPane.showMessageDialog(this, ex.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
    }

    void refreshDbInfo() {
        int total = 0, dbOnly = 0;
        for (NodeEntry n : state.nodes()) { total++; if (n.fromDb) dbOnly++; }
        String file = state.nodeDb() == null ? "no database" : state.nodeDb().path().toString();
        long saved = state.nodeDb() == null ? 0 : state.nodeDb().lastSaved();
        dbInfo.setText(String.format("Node database: %s  ·  %d nodes (%d remembered from earlier sessions, shown grey)  ·  saved %s",
                file, total, dbOnly, saved == 0 ? "never" : Fmt.ago(saved) + " ago"));
    }

    void reload() {
        refreshDbInfo();
        int selNum = 0;
        int r = table.getSelectedRow();
        if (r >= 0) { int mr = table.convertRowIndexToModel(r); if (mr < model.rows.size()) selNum = model.rows.get(mr).num; }
        model.rows = state.nodes();
        model.fireTableDataChanged();
        for (int i = 0; i < model.rows.size(); i++) {
            if (model.rows.get(i).num == selNum) { int vr = table.convertRowIndexToView(i); if (vr >= 0) table.setRowSelectionInterval(vr, vr); break; }
        }
    }

    /** Cheap periodic refresh so the "last heard" column keeps ticking. */
    void tick() {
        if (model.rows.isEmpty()) return;
        model.fireTableRowsUpdated(0, model.rows.size() - 1);
    }

    /** 1.29.12: "Send my position" – our position to one node, asking for theirs back. */
    private void sendMyPosition(NodeEntry n) {
        try {
            if (!client.sendPositionTo(n.num))
                JOptionPane.showMessageDialog(this, "This radio has no position to send yet. Set a fixed position (Map tab: right-click → Set as my fixed position) or let its GPS get a fix.");
        } catch (IOException ex) { error(ex); }
    }
}
