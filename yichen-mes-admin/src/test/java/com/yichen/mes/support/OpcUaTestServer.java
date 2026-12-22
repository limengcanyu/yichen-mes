package com.yichen.mes.support;

import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.UaNodeManager;
import org.eclipse.milo.opcua.sdk.server.api.AddressSpaceFilter;
import org.eclipse.milo.opcua.sdk.server.api.ManagedAddressSpaceFragment;
import org.eclipse.milo.opcua.sdk.server.api.NodeManager;
import org.eclipse.milo.opcua.sdk.server.api.SimpleAddressSpaceFilter;
import org.eclipse.milo.opcua.sdk.server.api.config.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.Identifiers;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.server.EndpointConfiguration;

import java.net.ServerSocket;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 测试用最小 OPC-UA Server：真 Server（Milo sdk-server）+ 自签证书 + 匿名 + SecurityPolicy.None。
 *
 * <p>与 M33 的 {@link ModbusTestServer} 同一口径：<b>不 mock 协议层</b>，让「真 Server → 真客户端 →
 * 通道/点位 → 轮询 → 库内信号」整条链路被真实跑一遍。这里只保留「起服务 + 放几个变量节点 + 改值」，
 * 不做 Browse 树、不做订阅，够 MES 轮询用。
 */
public class OpcUaTestServer implements AutoCloseable {

    private final OpcUaServer server;
    private final int port;
    private final int namespaceIndex;
    private final UaNodeManager nodeManager = new UaNodeManager();
    private final Map<String, UaVariableNode> nodes = new ConcurrentHashMap<>();

    public OpcUaTestServer() throws Exception {
        int bindPort = freePort();
        KeyPair keyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
        X509Certificate certificate = new SelfSignedCertificateBuilder(keyPair)
                .setCommonName("Yichen OPC-UA Test")
                .setOrganization("Yichen")
                .setCountryCode("CN")
                .setApplicationUri("urn:yichen:mes:test-server")
                .addDnsName("localhost")
                .addIpAddress("127.0.0.1")
                .build();

        EndpointConfiguration endpoint = EndpointConfiguration.newBuilder()
                .setBindAddress("127.0.0.1")
                .setBindPort(bindPort)
                .setHostname("localhost")
                .setPath("/")
                .setCertificate(certificate)
                .setSecurityPolicy(SecurityPolicy.None)
                .setSecurityMode(MessageSecurityMode.None)
                .addTokenPolicies(new UserTokenPolicy("anonymous", UserTokenType.Anonymous, null, null, null))
                .build();

        OpcUaServerConfig config = OpcUaServerConfig.builder()
                .setApplicationUri("urn:yichen:mes:test-server")
                .setApplicationName(LocalizedText.english("Yichen OPC-UA Test"))
                .setProductUri("urn:yichen:mes:test-server")
                .setCertificateManager(new DefaultCertificateManager(keyPair, certificate))
                .setEndpoints(Set.of(endpoint))
                .build();

        this.server = new OpcUaServer(config);
        this.server.startup().get(30, TimeUnit.SECONDS);
        this.port = bindPort;
        this.namespaceIndex = server.getNamespaceTable().addUri("urn:yichen:test").intValue();
        // 裸 NodeManager 只进「已注册登记表」，不参与读请求路由（AddressSpaceComposite 按 filter 分发），
        // 必须包成 AddressSpaceFragment 并显式给出 filter，否则服务端对所有读返回 Bad_NodeIdUnknown。
        UaNodeManager nm = nodeManager;
        server.getAddressSpaceManager().register(new ManagedAddressSpaceFragment(server, nm) {
            @Override
            public AddressSpaceFilter getFilter() {
                return SimpleAddressSpaceFilter.create(nm::containsNode);
            }

            // 测试服务只做 Read 不做订阅，订阅侧四个钩子给空实现
            @Override
            public void onDataItemsCreated(
                    java.util.List<org.eclipse.milo.opcua.sdk.server.api.DataItem> dataItems) {
            }

            @Override
            public void onDataItemsModified(
                    java.util.List<org.eclipse.milo.opcua.sdk.server.api.DataItem> dataItems) {
            }

            @Override
            public void onDataItemsDeleted(
                    java.util.List<org.eclipse.milo.opcua.sdk.server.api.DataItem> dataItems) {
            }

            @Override
            public void onMonitoringModeChanged(
                    java.util.List<org.eclipse.milo.opcua.sdk.server.api.MonitoredItem> monitoredItems) {
            }
        });
    }

    public int port() {
        return port;
    }

    /** ns=2;s=name 形式的地址（命名空间号由 server 分配，不假设是 2） */
    public String addressOf(String name) {
        return "ns=" + namespaceIndex + ";s=" + name;
    }

    public void addUInt32(String name, long value) {
        add(name, Identifiers.UInt32, new Variant(UInteger.valueOf(value)));
    }

    public void addFloat(String name, float value) {
        add(name, Identifiers.Float, new Variant(value));
    }

    public void addBoolean(String name, boolean value) {
        add(name, Identifiers.Boolean, new Variant(value));
    }

    /** 改值（模拟 PLC 里计数在涨、状态在变） */
    public void setUInt32(String name, long value) {
        set(name, new Variant(UInteger.valueOf(value)));
    }

    public void setBoolean(String name, boolean value) {
        set(name, new Variant(value));
    }

    /** 质量位变 Bad（现场常见的「节点在但值不可信」） */
    public void setBadQuality(String name) {
        UaVariableNode node = nodes.get(name);
        Variant current = node.getValue().getValue();
        node.setValue(new DataValue(current, new StatusCode(StatusCodes.Bad_InternalError),
                new DateTime(System.currentTimeMillis())));
    }

    private void set(String name, Variant value) {
        UaVariableNode node = nodes.get(name);
        node.setValue(new DataValue(value, StatusCode.GOOD, new DateTime(System.currentTimeMillis())));
    }

    private void add(String name, NodeId dataType, Variant initial) {
        NodeId nodeId = new NodeId(namespaceIndex, name);
        UaNodeContext context = new UaNodeContext() {
            @Override
            public OpcUaServer getServer() {
                return server;
            }

            @Override
            public NodeManager<UaNode> getNodeManager() {
                return nodeManager;
            }
        };
        UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(context)
                .setNodeId(nodeId)
                .setBrowseName(new QualifiedName(namespaceIndex, name))
                .setDisplayName(LocalizedText.english(name))
                .setDataType(dataType)
                .setTypeDefinition(Identifiers.BaseDataVariableType)
                .setAccessLevel(AccessLevel.READ_WRITE)
                .setUserAccessLevel(AccessLevel.READ_WRITE)
                .setValue(new DataValue(initial, StatusCode.GOOD, new DateTime(System.currentTimeMillis())))
                .build();
        nodeManager.addNode(node);
        nodes.put(name, node);
    }

    @Override
    public void close() {
        try {
            server.shutdown().get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 测试收尾，关不掉也不影响断言结果
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
