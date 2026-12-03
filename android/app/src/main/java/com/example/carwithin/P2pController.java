package com.example.carwithin;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.*;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.*;
import android.os.*;
import java.net.*;
import java.util.*;
import java.util.function.Consumer;

/** All manager callbacks and state live on the main thread. Never expose a route before owner validation. */
@SuppressLint("MissingPermission")
public final class P2pController {
    public record Route(Target target, String iface, Inet4Address local, Inet4Address remote, Network network) {}
    public record GroupInfo(String name, String address) {}
    public interface Listener {
        void log(String message);
        void peers(List<WifiP2pDevice> peers);
        void route(Route route);
        void connectionStatus(String message, boolean connecting);
        default void connectionFailed(String message) {}
    }
    public interface GroupDescriptionListener {
        void onGroup(GroupInfo info);
    }
    private final Context context;
    private final Listener listener;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final WifiP2pManager manager;
    private WifiP2pManager.Channel channel;
    private Target target;
    private boolean relaxedOwnerMatch;
    private String ownedGroupName = "";
    private String ownedOwnerAddress = "";
    private Route route;
    private int generation, verification;
    private boolean closed, connecting, awaitingGroup, userDisconnect;
    private String submittedPeerAddress = "";
    private boolean wifiDirectWarningShown;
    private ClientGroupRemoval clientGroupRemoval;
    private final BroadcastReceiver receiver=new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a=i.getAction();
            if(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(a)) {
                boolean enabled=i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE,-1)==WifiP2pManager.WIFI_P2P_STATE_ENABLED;
                listener.log(enabled?"P2P 可用":"P2P 未启用，请检查 Wi-Fi 和系统定位开关");
                if(!enabled)fail("请开启 Wi-Fi 后重试");
            } else if(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(a))refreshPeers();
            else if(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) {
                NetworkInfo info=i.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO);
                if(info!=null && !info.isConnected()) {
                    if(route!=null) {
                        ownedGroupName = "";
                        ownedOwnerAddress = "";
                        fail("P2P 链路已断开");
                    }
                }
                else verify(generation);
            }
        }
    };
    public P2pController(Context context,Listener listener) {
        this.context=context;this.listener=listener;
        manager=(WifiP2pManager)context.getSystemService(Context.WIFI_P2P_SERVICE);
        if(manager!=null)channel=manager.initialize(context,Looper.getMainLooper(),()->{
            channel=null;fail("P2P 系统通道已关闭，请重新打开 App");
        });
        IntentFilter f=new IntentFilter();
        f.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if(Build.VERSION.SDK_INT>=33)context.registerReceiver(receiver,f,Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(receiver,f);
    }
    private boolean ready() {
        if(closed||manager==null||channel==null){listener.log("此设备的 P2P 服务不可用");return false;}
        String permission=Build.VERSION.SDK_INT>=33?Manifest.permission.NEARBY_WIFI_DEVICES:Manifest.permission.ACCESS_FINE_LOCATION;
        if(context.checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED){listener.log("请先授予附近 Wi-Fi / 定位权限");return false;}
        return true;
    }
    public void scan() {
        if(connecting || clientGroupRemoval != null || P2pGroupOwnership.hotspotInUse() || !ready())return;
        if(!wifiDirectDeclared() && !wifiDirectWarningShown) {
            wifiDirectWarningShown=true;
            listener.log("此系统未声明 Wi-Fi Direct 支持（鸿蒙/卓易通常见），WLAN 直连可能不可用");
        }
        if(route==null)listener.connectionStatus("正在扫描 P2P 设备…",false);
        manager.discoverPeers(channel,new WifiP2pManager.ActionListener() {
            @Override public void onSuccess(){refreshPeers();}
            @Override public void onFailure(int reason){
                String message=scanFailureMessage(reason);
                listener.log(message);
                if(!connecting && route==null)listener.connectionStatus(message,false);
            }
        });
    }

    private boolean wifiDirectDeclared() {
        return context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT);
    }

    private String scanFailureMessage(int reason) {
        if(!wifiDirectDeclared()) {
            return "P2P 扫描失败：当前系统未提供 Wi-Fi Direct（鸿蒙/卓易通常见）。"
                    + "请换一台安卓手机，或改用支持手机热点的仪表";
        }
        String detail;
        if(reason==WifiP2pManager.P2P_UNSUPPORTED) detail="系统不支持 Wi-Fi Direct";
        else if(reason==WifiP2pManager.BUSY) detail="P2P 正忙，请稍后重试";
        else detail="错误码 "+reason;
        return "P2P 扫描失败（"+detail+"），请检查 Wi-Fi 和定位开关";
    }

    private void refreshPeers() {
        if(ready())manager.requestPeers(channel,list->{
            if(closed)return;
            listener.peers(new ArrayList<>(list.getDeviceList()));
            if(!connecting && route==null)listener.connectionStatus(
                    list.getDeviceList().isEmpty()?"正在查找设备，请确认仪表已开启投屏":"请选择要连接的仪表",false);
        });
    }

    public boolean connect(Target wanted, boolean automatic) {
        return connect(wanted, automatic, false);
    }

    public boolean connect(Target wanted, boolean automatic, boolean relaxedOwner) {
        if(!ready() || connecting || P2pGroupOwnership.hotspotInUse())return false;
        if(route!=null && route.target().equals(wanted))return true;
        int gen=++generation;
        target=wanted;
        relaxedOwnerMatch=relaxedOwner;
        invalidate();
        connecting=true;
        awaitingGroup=false;
        if (clientGroupRemoval != null) {
            updateStatus("正在等待旧 WLAN 直连组断开…");
            clientGroupRemoval.waiters.add(cleared -> {
                if (!current(gen)) return;
                if (cleared) connectAfterGroupRemoval(gen, automatic);
                else fail("未能确认旧 WLAN 直连组已断开，请在系统设置检查后重试");
            });
        } else {
            connectAfterGroupRemoval(gen, automatic);
        }
        return true;
    }

    private void connectAfterGroupRemoval(int gen, boolean automatic) {
        if (!ready() || P2pGroupOwnership.hotspotInUse()) {
            fail("WLAN 直连暂不可用，请稍后重试");
            return;
        }
        updateStatus(automatic?"正在尝试重连上次的仪表…":"正在查找所选仪表…");
        manager.requestGroupInfo(channel,group->{
            if(!current(gen))return;
            if(group==null) {
                ownedGroupName = "";
                ownedOwnerAddress = "";
                findTarget(gen, SystemClock.elapsedRealtime()+10000, true);
            } else if(matchesGroup(group)) {
                rememberClientGroup(group);
                awaitingGroup=true;
                verify(gen);
            } else if(automatic || !matchesOwnedGroup(group)) {
                fail("已有其他 WLAN 直连组，请先在系统设置断开后重试");
            } else {
                ClientGroupRemoval removal = new ClientGroupRemoval(channel);
                clientGroupRemoval = removal;
                removal.waiters.add(cleared -> {
                    if (!current(gen)) return;
                    if (cleared) findTarget(gen, SystemClock.elapsedRealtime() + 10_000, true);
                    else fail("未能确认旧 WLAN 直连组已断开，请在系统设置检查后重试");
                });
                removal.start();
            }
        });
        main.postDelayed(()->{
            if(!current(gen) || !connecting)return;
            beginClientGroupRemoval();
            fail("P2P 连接超时，请检查仪表投屏模式后重试");
        },35000);
    }

    private boolean matchesOwnedGroup(WifiP2pGroup group) {
        String ownerAddress = group.getOwner() == null ? "" : group.getOwner().deviceAddress;
        return P2pGroupOwnership.matchesClient(
                ownedGroupName, ownedOwnerAddress, group.isGroupOwner(), group.getNetworkName(), ownerAddress
        );
    }

    /** Adopts an already-formed Wi-Fi Direct group (e.g. formed in system settings or a previous round). */
    public boolean adoptActiveGroup(String fallbackName, String expectedAddress) {
        if(!ready() || connecting || clientGroupRemoval != null || P2pGroupOwnership.hotspotInUse())return false;
        int gen=++generation;
        relaxedOwnerMatch=true;
        invalidate();
        connecting=true;
        awaitingGroup=true;
        updateStatus("正在检测当前已连接的 WLAN 直连组…");
        manager.requestGroupInfo(channel,group->{
            if(!current(gen))return;
            if(group==null || group.isGroupOwner() || group.getOwner()==null) {
                fail("当前没有已连接的车机 WLAN 直连组，请点击扫描仪表连接");
                return;
            }
            WifiP2pDevice owner=group.getOwner();
            if(!P2pGroupOwnership.usableAddress(expectedAddress)
                    || !P2pGroupOwnership.usableAddress(owner.deviceAddress)) {
                fail("当前 WLAN 直连组主没有可确认的地址，请手动扫描选择仪表");
                return;
            }
            if(!expectedAddress.equalsIgnoreCase(owner.deviceAddress)) {
                fail("当前 WLAN 直连组主已变化，请重新确认仪表");
                return;
            }
            String devName=(owner.deviceName!=null && !owner.deviceName.isBlank()) ? owner.deviceName
                    : (group.getNetworkName()!=null && !group.getNetworkName().isBlank() ? group.getNetworkName() : fallbackName);
            String mac=(owner.deviceAddress!=null && owner.deviceAddress.matches("(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}"))
                    ? owner.deviceAddress : "02:00:00:00:00:00";
            target=new Target(devName,mac);
            rememberClientGroup(group);
            verify(gen);
        });
        return true;
    }

    public void describeActiveGroup(GroupDescriptionListener listener) {
        if(!ready()) {
            listener.onGroup(null);
            return;
        }
        manager.requestGroupInfo(channel,group->{
            if(group==null || group.isGroupOwner() || group.getOwner()==null) {
                listener.onGroup(null);
                return;
            }
            WifiP2pDevice owner=group.getOwner();
            String name=(owner.deviceName!=null && !owner.deviceName.isBlank()) ? owner.deviceName
                    : (group.getNetworkName()!=null && !group.getNetworkName().isBlank() ? group.getNetworkName() : "未知仪表");
            String mac=(owner.deviceAddress!=null && !owner.deviceAddress.isBlank()) ? owner.deviceAddress : "";
            listener.onGroup(P2pGroupOwnership.usableAddress(mac) ? new GroupInfo(name,mac) : null);
        });
    }

    private void findTarget(int gen, long deadline, boolean startDiscovery) {
        if(!current(gen))return;
        manager.requestPeers(channel,list->{
            if(!current(gen))return;
            List<WifiP2pDevice> hits=new ArrayList<>();
            for(WifiP2pDevice peer:list.getDeviceList()) {
                boolean hit = relaxedOwnerMatch
                        ? target.matchesEasyConnPeer(peer.deviceName, peer.deviceAddress)
                        : target.matches(peer.deviceName, peer.deviceAddress);
                if(hit) hits.add(peer);
            }
            if(hits.size()==1) {
                startConnect(gen,hits.get(0).deviceAddress);
                return;
            }
            if(hits.size()>1) {
                fail("发现多台匹配的仪表，请手动扫描并选择要连接的那一台");
                return;
            }
            if(SystemClock.elapsedRealtime()>=deadline) {
                fail("未找到所选仪表，请开启仪表投屏后重试");
                return;
            }
            if(startDiscovery)manager.discoverPeers(channel,action("扫描仪表",()->{},gen));
            main.postDelayed(()->findTarget(gen,deadline,false),800);
        });
    }

    private void startConnect(int gen, String address) {
        if (P2pGroupOwnership.hotspotInUse()) {
            fail("手机正在准备或使用 WLAN 直连热点");
            return;
        }
        WifiP2pConfig config=new WifiP2pConfig();
        config.deviceAddress=address;
        config.wps.setup=WpsInfo.PBC;
        config.groupOwnerIntent=0;
        updateStatus("正在连接 "+target.name()+"，请留意系统提示");
        submittedPeerAddress = address;
        manager.connect(channel,config,action("连接请求",()->{
            awaitingGroup=true;
            verify(gen);
        },gen));
    }

    private boolean matchesGroup(WifiP2pGroup group) {
        WifiP2pDevice owner=group.getOwner();
        if (group.isGroupOwner() || owner==null || target==null) return false;
        return relaxedOwnerMatch
                ? target.matchesEasyConnOwner(owner.deviceName,group.getNetworkName(),owner.deviceAddress)
                : target.matchesOwner(owner.deviceName,group.getNetworkName(),owner.deviceAddress);
    }

    private void updateStatus(String message) {
        listener.connectionStatus(message,connecting);
        listener.log(message);
    }

    private void fail(String message) {
        generation++;
        target=null;
        connecting=false;
        awaitingGroup=false;
        submittedPeerAddress="";
        invalidate();
        updateStatus(message);
        if (!userDisconnect) listener.connectionFailed(message);
    }

    private boolean current(int gen){return !closed&&generation==gen;}
    private void verify(int gen) {
        if(!awaitingGroup || target==null || !ready())return;
        int check=++verification;
        manager.requestConnectionInfo(channel,info->{
            if(!current(gen)||verification!=check)return;
            if(!info.groupFormed) {
                if(route!=null)fail("P2P 链路已断开");
                else retryVerification(gen,check);
                return;
            }
            manager.requestGroupInfo(channel,group->{
                if(!current(gen)||verification!=check)return;
                if(group==null) {
                    retryVerification(gen,check);
                    return;
                }
                if(info.isGroupOwner||!matchesGroup(group)) {
                    fail("P2P 组主身份与所选仪表不符，连接未通过核对；请断开后手动扫描并选择仪表");
                    return;
                }
                rememberClientGroup(group);
                try {
                    if(!(info.groupOwnerAddress instanceof Inet4Address))throw new IllegalStateException("未获得仪表 IPv4");
                    Inet4Address gateway=(Inet4Address)info.groupOwnerAddress;
                    String iface=group.getInterface();
                    Inet4Address local=findLocalIpv4(iface,gateway);
                    if(local==null) {retryVerification(gen,check);return;}
                    ConnectivityManager cm=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
                    Network network=null;
                    for(Network n:cm.getAllNetworks()) {
                        LinkProperties lp=cm.getLinkProperties(n);
                        if(lp!=null && iface!=null && iface.equals(lp.getInterfaceName()))network=n;
                    }
                    Route next=new Route(target,iface!=null?iface:"p2p0",local,gateway,network);
                    connecting=false;
                    if(route!=null && route.equals(next))return;
                    verification++;
                    route=next;
                    listener.log("身份已核对："+target.name()+" ("+group.getNetworkName()+")，"+next.iface()+" "+local.getHostAddress()+" → "+gateway.getHostAddress());
                    listener.route(next);
                } catch(Exception e){
                    if(connecting)retryVerification(gen,check);
                    else fail("P2P 路由不可用："+e.getMessage());
                }
            });
        });
    }

    private void rememberClientGroup(WifiP2pGroup group) {
        String groupName = group.getNetworkName();
        String ownerAddress = group.getOwner().deviceAddress;
        if (groupName == null || groupName.isBlank() || !P2pGroupOwnership.usableAddress(ownerAddress)) return;
        ownedGroupName = groupName;
        ownedOwnerAddress = ownerAddress;
        submittedPeerAddress = "";
    }
    private static Inet4Address findLocalIpv4(String iface, Inet4Address gateway) throws SocketException {
        Inet4Address fallback = null;
        if (iface != null && !iface.isBlank()) {
            NetworkInterface ni = NetworkInterface.getByName(iface);
            if (ni != null) {
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address ip && !ip.isLoopbackAddress() && !ip.equals(gateway)) {
                        if (sharesSubnet(ip, ia.getNetworkPrefixLength(), gateway)) return ip;
                        if (fallback == null) fallback = ip;
                    }
                }
            }
        }
        Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
        if (all != null) {
            while (all.hasMoreElements()) {
                NetworkInterface ni = all.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                if (iface != null && !iface.isBlank() && !iface.equals(name) && !name.startsWith("p2p")) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address ip && !ip.isLoopbackAddress() && !ip.equals(gateway)) {
                        if (sharesSubnet(ip, ia.getNetworkPrefixLength(), gateway)) return ip;
                        if (fallback == null && name.startsWith("p2p")) fallback = ip;
                    }
                }
            }
        }
        return fallback;
    }

    private static boolean sharesSubnet(Inet4Address local, short prefixLen, Inet4Address gateway) {
        if (prefixLen < 1 || prefixLen > 32) return false;
        int mask = -1 << (32 - prefixLen);
        return (ipv4ToInt(local) & mask) == (ipv4ToInt(gateway) & mask);
    }

    private static int ipv4ToInt(Inet4Address addr) {
        byte[] b = addr.getAddress();
        return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
    }

    private void retryVerification(int gen, int check) {
        if(connecting)main.postDelayed(()->{if(current(gen)&&verification==check)verify(gen);},500);
    }
    private WifiP2pManager.ActionListener action(String name,Runnable success,int gen) {
        return new WifiP2pManager.ActionListener() {
            @Override public void onSuccess(){if(current(gen))success.run();}
            @Override public void onFailure(int reason){if(current(gen))fail(name+"失败（"+reason+"），请检查 Wi-Fi 和仪表状态");}
        };
    }
    private void invalidate(){verification++;route=null;listener.route(null);}
    public void disconnect() {
        beginClientGroupRemoval();
        userDisconnect = true;
        try {
            fail("已断开 P2P");
        } finally {
            userDisconnect = false;
        }
    }

    private void beginClientGroupRemoval() {
        if (clientGroupRemoval != null || (ownedGroupName.isBlank() && submittedPeerAddress.isBlank())
                || P2pGroupOwnership.hotspotInUse() || !ready()) return;
        clientGroupRemoval = new ClientGroupRemoval(channel);
        clientGroupRemoval.start();
    }

    void afterClientGroupRemoval(Consumer<Boolean> callback) {
        if (clientGroupRemoval != null) {
            clientGroupRemoval.waiters.add(callback);
        } else {
            callback.accept(ownedGroupName.isBlank());
        }
    }

    private final class ClientGroupRemoval {
        private final WifiP2pManager.Channel removalChannel;
        private String groupName = ownedGroupName;
        private String ownerAddress = ownedOwnerAddress;
        private final String pendingPeerAddress = submittedPeerAddress;
        private final List<Consumer<Boolean>> waiters = new ArrayList<>();
        private final Runnable poll = this::query;
        private final Runnable timeout = () -> finish(false, false);
        private boolean removalAccepted;
        private long cancelObservationEnds;

        ClientGroupRemoval(WifiP2pManager.Channel removalChannel) {
            this.removalChannel = removalChannel;
        }

        void start() {
            main.postDelayed(timeout, 5_000);
            query();
        }

        private void query() {
            if (clientGroupRemoval != this) return;
            try {
                manager.requestGroupInfo(removalChannel, this::onGroup);
            } catch (RuntimeException error) {
                finish(false, false);
            }
        }

        private void onGroup(WifiP2pGroup group) {
            if (clientGroupRemoval != this) return;
            if (group == null) {
                boolean cancelSettled = cancelObservationEnds > 0
                        && SystemClock.elapsedRealtime() >= cancelObservationEnds;
                if (!groupName.isBlank() || pendingPeerAddress.isBlank() || cancelSettled) {
                    finish(true, true);
                } else if (cancelObservationEnds == 0) {
                    cancelPendingClient();
                } else {
                    main.postDelayed(poll, 200);
                }
                return;
            }
            String groupOwner = group.getOwner() == null ? "" : group.getOwner().deviceAddress;
            if (groupName.isBlank() && P2pGroupOwnership.matchesClient(
                    group.getNetworkName(), pendingPeerAddress,
                    group.isGroupOwner(), group.getNetworkName(), groupOwner
            )) {
                groupName = group.getNetworkName();
                ownerAddress = groupOwner;
                rememberClientGroup(group);
            }
            if (!P2pGroupOwnership.matchesClient(
                    groupName, ownerAddress, group.isGroupOwner(), group.getNetworkName(), groupOwner
            )) {
                finish(false, true);
                return;
            }
            if (removalAccepted) {
                main.postDelayed(poll, 200);
                return;
            }
            try {
                manager.removeGroup(removalChannel, new WifiP2pManager.ActionListener() {
                    @Override public void onSuccess() {
                        if (clientGroupRemoval != ClientGroupRemoval.this) return;
                        removalAccepted = true;
                        main.postDelayed(poll, 200);
                    }
                    @Override public void onFailure(int reason) {
                        if (clientGroupRemoval == ClientGroupRemoval.this) main.postDelayed(poll, 200);
                    }
                });
            } catch (RuntimeException error) {
                finish(false, false);
            }
        }

        private void cancelPendingClient() {
            cancelObservationEnds = Long.MAX_VALUE;
            try {
                manager.cancelConnect(removalChannel, new WifiP2pManager.ActionListener() {
                    @Override public void onSuccess() {
                        if (clientGroupRemoval != ClientGroupRemoval.this) return;
                        cancelObservationEnds = SystemClock.elapsedRealtime() + 1_500;
                        main.postDelayed(poll, 200);
                    }
                    @Override public void onFailure(int reason) {
                        if (clientGroupRemoval == ClientGroupRemoval.this) main.postDelayed(poll, 200);
                    }
                });
            } catch (RuntimeException error) {
                finish(false, false);
            }
        }

        private void finish(boolean cleared, boolean forgetGroup) {
            if (clientGroupRemoval != this) return;
            clientGroupRemoval = null;
            main.removeCallbacks(timeout);
            main.removeCallbacks(poll);
            if (forgetGroup) {
                ownedGroupName = "";
                ownedOwnerAddress = "";
            }
            if (closed) {
                closeChannel();
                return;
            }
            if (!cleared) listener.log("未能确认旧 WLAN 直连组已断开");
            for (Consumer<Boolean> waiter : waiters) waiter.accept(cleared);
        }
    }

    private void closeChannel() {
        main.removeCallbacksAndMessages(null);
        if (channel != null) {
            if (Build.VERSION.SDK_INT >= 27) channel.close();
            channel = null;
        }
    }
    public void close() {
        generation++;closed=true;invalidate();context.unregisterReceiver(receiver);
        if (clientGroupRemoval == null) closeChannel();
    }
}
