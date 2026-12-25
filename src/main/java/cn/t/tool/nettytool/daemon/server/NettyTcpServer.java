package cn.t.tool.nettytool.daemon.server;

import cn.t.tool.nettytool.daemon.listener.DaemonListener;
import cn.t.tool.nettytool.initializer.NettyTcpChannelInitializer;
import cn.t.util.common.CollectionUtil;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.*;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.AttributeKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class NettyTcpServer extends AbstractDaemonServer {

    private static final Logger logger = LoggerFactory.getLogger(NettyTcpServer.class);

    private NettyTcpChannelInitializer channelInitializer;
    private final EventLoopGroup bossGroup;
    private final EventLoopGroup workerGroup;
    private final boolean syncClose;
    private final Map<ChannelOption<?>, Object> childOptions = new ConcurrentHashMap<>();
    private final Map<AttributeKey<?>, Object> childAttrs = new ConcurrentHashMap<>();
    private Channel serverChannel;

    public void doStart() {
        ServerBootstrap bootstrap = new ServerBootstrap();
        //具体配置参考io.netty.channel.ChannelConfig(for SocketChannel)和io.netty.channel.socket.ServerSocketChannelConfig(for ServerSocketChannel)说明。

        //ChannelOption.TCP_NODELAY
        //延时要求较高时开启此选项，用来禁用Nagle算法

        //ChannelOption.SO_REUSEADDR
        //kill掉进程后端口会进入短暂的TIME_WAIT状态, 开启此选项果此端口正在使用的话，bind就会把端口“抢”过来

        // ChannelOption.SO_BACKLOG
        // TCP 存在 syns queue（半连接队列）与 accept queue（全连接队列）
        // 半连接：服务端收到 SYN、回复 SYN+ACK，尚未收到客户端第三次握手 ACK（状态 SYN_RCVD）
        // 全连接：服务端收到客户端第三次 ACK，三次握手完成，连接进入 ESTABLISHED，等待应用调用 accept 取出
        // accept queue 队列上限：取 listen 传入 backlog 与内核参数 /proc/sys/net/core/somaxconn 的较小值，somaxconn 默认一般为 128
        // 当 accept queue 满时，Linux 默认策略是丢弃新完成握手的连接；可通过 tcp_abort_on_overflow 配置为发送 RST，此时客户端才可能收到连接拒绝
        // 注意：backlog 在现代 Linux 控制的是全连接队列上限，半连接队列由 tcp_max_syn_backlog 等内核参数控制


        //ChannelOption.SO_KEEPALIVE
        //鸡肋，该选项依赖系统内核，不容易修改，不推荐使用，使用IdleHandler代替即可
        //当server检测到超过一定时间(/proc/sys/net/ipv4/tcp_keepalive_time 7200 即2小时)没有数据传输,那么会向client端发送一个keepalive packet
        bootstrap.group(bossGroup, workerGroup).channel(NioServerSocketChannel.class).option(ChannelOption.SO_BACKLOG,1024);
        //childOption
        if(!childOptions.containsKey(ChannelOption.TCP_NODELAY)) {
            bootstrap.childOption(ChannelOption.TCP_NODELAY, Boolean.FALSE);
        }
        if(!childOptions.containsKey(ChannelOption.SO_REUSEADDR)) {
            bootstrap.childOption(ChannelOption.SO_REUSEADDR, Boolean.TRUE);
        }
        if(!childOptions.containsKey(ChannelOption.ALLOCATOR)) {
            bootstrap.childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT);
        }
        for(Map.Entry<ChannelOption<?>, Object> entry: childOptions.entrySet()) {
            @SuppressWarnings("unchecked")
            ChannelOption<Object> key = (ChannelOption<Object>) entry.getKey();
            bootstrap.childOption(key, entry.getValue());
        }
        //childAttr
        if(!CollectionUtil.isEmpty(childAttrs)) {
            for(Map.Entry<AttributeKey<?>, Object> entry: childAttrs.entrySet()) {
                @SuppressWarnings("unchecked")
                AttributeKey<Object> key = (AttributeKey<Object>) entry.getKey();
                bootstrap.childAttr(key, entry.getValue());
            }
        }
        bootstrap.childHandler(channelInitializer);
        try {
            logger.info("TCP Server: [{}] is going to start", name);
            ChannelFuture bindFuture = bootstrap.bind(port).addListener((ChannelFutureListener)bindAsyncFuture -> {
                if(bindAsyncFuture.isSuccess()) {
                    if(port == 0) {
                        actualPort = ((InetSocketAddress)bindAsyncFuture.channel().localAddress()).getPort();
                    } else {
                        actualPort = port;
                    }
                    logger.info("TCP Server: [{}] has bound successfully, port: {}", name, actualPort);
                    if (!CollectionUtil.isEmpty(daemonListenerList)) {
                        for (DaemonListener listener: daemonListenerList) {
                            try {
                                listener.startup(this, bindAsyncFuture.channel());
                            } catch (Throwable t) {
                                logger.error(t.getMessage(), t);
                            }
                        }
                    }
                    bindAsyncFuture.channel().closeFuture().addListener((ChannelFutureListener)closeAsyncFuture -> {
                        logger.info("TCP [Server]: [{}] is closed", name);
                        callListenerClose(closeAsyncFuture.channel(), closeAsyncFuture.cause(), "close");
                    });
                } else {
                    logger.error("TCP Server: [{}] failed to bind port: {}", name, port, bindAsyncFuture.cause());
                    callListenerClose(bindAsyncFuture.channel(), bindAsyncFuture.cause(), "bind");
                }
            });
            serverChannel = bindFuture.channel();
            if(syncClose) {
                logger.info("TCP Server: [{}] is going to sync close", name);
                serverChannel.closeFuture().sync();
            }
        } catch (Exception e) {
            logger.error("TCP Server: [{}] failed to start", name, e);
        }
    }

    private void callListenerClose(Channel channel, Throwable cause, String stage) {
        if(CollectionUtil.isEmpty(daemonListenerList)) {
            if(cause == null) {
                logger.info("TCP Server: [{}] close, stage: {}", name, stage);
            } else {
                logger.error("TCP Server: [{}] close, stage: {}", name, stage, cause);
            }
        } else {
            if(cause == null) {
                for (DaemonListener listener: daemonListenerList) {
                    listener.close(this, channel);
                }
            } else {
                for (DaemonListener listener: daemonListenerList) {
                    listener.close(this, channel, cause);
                }
            }
        }
    }

    @Override
    public synchronized void doClose() {
        if(serverChannel != null && serverChannel.isOpen()) {
            serverChannel.close();
        }
    }

    public NettyTcpServer(String name, int port, NettyTcpChannelInitializer channelInitializer, EventLoopGroup bossGroup, EventLoopGroup workerGroup, boolean syncClose) {
        super(name, port);
        this.channelInitializer = channelInitializer;
        this.bossGroup = bossGroup;
        this.workerGroup = workerGroup;
        this.syncClose = syncClose;
    }

    public NettyTcpServer setChannelInitializer(NettyTcpChannelInitializer channelInitializer) {
        this.channelInitializer = channelInitializer;
        return this;
    }

    public <T> NettyTcpServer childAttr(AttributeKey<T> childKey, T value) {
        childAttrs.put(childKey, value);
        return this;
    }

    public <T> NettyTcpServer childOption(ChannelOption<T> childKey, T value) {
        childOptions.put(childKey, value);
        return this;
    }
}
