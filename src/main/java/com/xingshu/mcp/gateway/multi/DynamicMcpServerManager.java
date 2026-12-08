package com.xingshu.mcp.gateway.multi;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import com.xingshu.mcp.gateway.internal.GatewayToolReconciler;
import com.xingshu.mcp.gateway.internal.GatewayToolRegistry;
import com.xingshu.mcp.gateway.metrics.GatewayMetricsRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * 多虚拟 MCP Server 运行时管理：按管理端清单动态增删分组，并把请求路由到对应分组的传输层。
 *
 * <p>
 * 设计要点：
 * </p>
 * <ol>
 * <li><b>单进程多端点</b>：每个分组一个独立 {@code McpSyncServer} + streamable transport，端点由清单指定
 * （如 {@code /mcp}、{@code /mcp/finance}）；</li>
 * <li><b>动态增删</b>：清单变更时增量创建 / 更新 / 销毁分组，无需重启网关；端点或 serverInfo 变更时重建，
 * 仅服务清单变更时原地更新；</li>
 * <li><b>路由分配</b>：{@link #route(ServerRequest)} 以请求路径在端点索引中 O(1) 命中分组，再委托该分组传输层的
 * {@code RouterFunction}；索引未命中时退回线性扫描兜底。</li>
 * </ol>
 */
@Component
public class DynamicMcpServerManager {

	private static final Logger log = LoggerFactory.getLogger(DynamicMcpServerManager.class);

	private final NacosMcpOperationService nacosService;

	private final GatewayMetricsRegistry metricsRegistry;

	private final GatewayToolRegistry toolRegistry;

	private final JsonMapper jsonMapper;

	private final ObjectProvider<GatewayToolReconciler> toolReconciler;

	private final ConcurrentMap<String, GroupServer> groups = new ConcurrentHashMap<>();

	/**
	 * 端点 → 分组实例，供路由 O(1) 精确匹配。
	 *
	 * <p>
	 * 与 {@link #groups} 在同一把锁内写、无锁读；端点变更是「先加新、后删旧」，并用带值比较的
	 * {@code remove} 防止误删已被新实例接管的端点。
	 * </p>
	 */
	private final ConcurrentMap<String, GroupServer> endpointIndex = new ConcurrentHashMap<>();

	private final Object reconcileLock = new Object();

	/** 关闭分组可能阻塞（watcher.stop 等待线程池退出），放到独立线程避免拖住清单监听线程。 */
	private final ExecutorService closeExecutor = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "mcp-server-closer");
		thread.setDaemon(true);
		return thread;
	});

	public DynamicMcpServerManager(NacosMcpOperationService nacosService, GatewayMetricsRegistry metricsRegistry,
			GatewayToolRegistry toolRegistry, JsonMapper jsonMapper,
			ObjectProvider<GatewayToolReconciler> toolReconciler) {
		this.nacosService = nacosService;
		this.metricsRegistry = metricsRegistry;
		this.toolRegistry = toolRegistry;
		this.jsonMapper = jsonMapper;
		this.toolReconciler = toolReconciler;
	}

	/**
	 * 将运行时收敛到期望清单：删除多余分组、创建缺失分组、更新服务集合或重建端点。
	 */
	public void reconcile(List<GatewayServerSpec> desiredSpecs) {
		Map<String, GatewayServerSpec> desired = new LinkedHashMap<>();
		Set<String> endpoints = new LinkedHashSet<>();
		for (GatewayServerSpec spec : desiredSpecs) {
			if (!endpoints.add(spec.endpoint())) {
				log.error("忽略重复端点的分组 [{}]：{} 已被占用", spec.name(), spec.endpoint());
				continue;
			}
			desired.put(spec.name(), spec);
		}
		synchronized (this.reconcileLock) {
			for (String name : new ArrayList<>(this.groups.keySet())) {
				if (desired.containsKey(name)) {
					continue;
				}
				GroupServer removed = this.groups.remove(name);
				if (removed != null) {
					unindex(removed);
					log.info("分组 [{}] 已从清单移除，开始异步关闭", name);
					closeAsync(removed);
				}
			}
			for (GatewayServerSpec spec : desired.values()) {
				GroupServer current = this.groups.get(spec.name());
				try {
					if (current == null) {
						create(spec);
					}
					else if (!current.spec().sameShape(spec)) {
						rebuild(current, spec);
					}
					else if (!current.serviceNames().equals(spec.serviceNames())) {
						log.info("分组 [{}] 服务清单变更：{} -> {}", spec.name(), current.serviceNames(),
								spec.serviceNames());
						current.updateServiceNames(spec.serviceNames());
						reconcileGroup(current);
					}
				}
				catch (Exception e) {
					log.error("应用分组 [{}] 失败，保留原状态", spec.name(), e);
				}
			}
			// 清单收敛后同步回收已下线服务的工具指标，避免 map 随历史工具名无界增长
			retainActiveMetrics();
		}
	}

	private void retainActiveMetrics() {
		Set<String> activeServices = new LinkedHashSet<>();
		for (GroupServer group : this.groups.values()) {
			activeServices.addAll(group.serviceNames());
		}
		this.metricsRegistry.retainServices(activeServices);
	}

	private void create(GatewayServerSpec spec) {
		GroupServer created = new GroupServer(spec, this.nacosService, this.metricsRegistry, this.toolRegistry,
				this.jsonMapper);
		this.groups.put(spec.name(), created);
		index(created);
		log.info("分组 [{}] 创建完成，当前分组数 {}", spec.name(), this.groups.size());
	}

	private void rebuild(GroupServer current, GatewayServerSpec spec) {
		GroupServer rebuilt = new GroupServer(spec, this.nacosService, this.metricsRegistry, this.toolRegistry,
				this.jsonMapper);
		this.groups.put(spec.name(), rebuilt);
		// 先发布新端点再回收旧端点：端点未变时 unindex 因值不匹配而失效，不会误删新实例
		index(rebuilt);
		unindex(current);
		closeAsync(current);
		log.info("分组 [{}] 端点/元数据变更，已重建", spec.name());
	}

	/** 端点索引登记（端点唯一性已在 {@link #reconcile(List)} 中前置校验）。 */
	private void index(GroupServer group) {
		this.endpointIndex.put(group.spec().endpoint(), group);
	}

	/** 仅当索引仍指向该实例时移除，避免端点被重建后的新实例接管时误删。 */
	private void unindex(GroupServer group) {
		this.endpointIndex.remove(group.spec().endpoint(), group);
	}

	private void reconcileGroup(GroupServer group) {
		GatewayToolReconciler reconciler = this.toolReconciler.getIfAvailable();
		if (reconciler == null) {
			return;
		}
		try {
			reconciler.reconcileGroup(group);
		}
		catch (Exception e) {
			log.error("分组 [{}] 工具对账失败", group.spec().name(), e);
		}
	}

	private void closeAsync(GroupServer group) {
		try {
			this.closeExecutor.execute(group::close);
		}
		catch (Exception e) {
			log.warn("调度分组 [{}] 关闭失败，直接关闭", group.spec().name());
			group.close();
		}
	}

	/**
	 * 动态路由：按请求路径精确查表，O(1) 定位分组；未命中返回 empty（由 WebFlux 继续匹配其他路由）。
	 *
	 * <p>
	 * 端点都是字面量路径（{@code /mcp}、{@code /mcp/{group}} 由管理端生成），因此一次哈希查找即可命中，
	 * 分组规模上百也不会产生逐组遍历开销。索引未命中时再退回线性扫描，用于兜住「索引与分组表更新的
	 * 瞬时窗口」以及未来可能出现通配端点的场景。
	 * </p>
	 */
	public Mono<HandlerFunction<ServerResponse>> route(ServerRequest request) {
		String path = request.uri().getPath();
		GroupServer target = this.endpointIndex.get(path);
		if (target == null) {
			// 兼容客户端带尾部斜杠（如 /mcp/）；Spring 的路径谓词默认不匹配尾斜杠，这里提前收敛
			target = this.endpointIndex.get(stripTrailingSlash(path));
		}
		if (target != null) {
			return match(target, request);
		}
		return routeFrom(activeGroups().iterator(), request);
	}

	/** 兜底：Spring Framework 7 的 {@code RouterFunction#route} 返回 Mono，用 {@code switchIfEmpty} 串联。 */
	private Mono<HandlerFunction<ServerResponse>> routeFrom(Iterator<GroupServer> iterator, ServerRequest request) {
		if (!iterator.hasNext()) {
			return Mono.empty();
		}
		GroupServer group = iterator.next();
		return match(group, request).switchIfEmpty(Mono.defer(() -> routeFrom(iterator, request)));
	}

	private Mono<HandlerFunction<ServerResponse>> match(GroupServer group, ServerRequest request) {
		return group.routerFunction()
			.route(request)
			.onErrorResume(e -> {
				log.debug("分组 [{}] 路由匹配异常: {}", group.spec().name(), e.getMessage());
				return Mono.empty();
			});
	}

	private static String stripTrailingSlash(String path) {
		return (path.length() > 1 && path.endsWith("/")) ? path.substring(0, path.length() - 1) : path;
	}

	/**
	 * 请求路径 → 分组名（鉴权 / 限流 / 调用明细使用）；未注册端点返回 {@code null}。
	 */
	public String groupOfPath(String path) {
		GroupServer target = this.endpointIndex.get(path);
		if (target == null) {
			target = this.endpointIndex.get(stripTrailingSlash(path));
		}
		if (target != null) {
			return target.spec().name();
		}
		String normalized = stripTrailingSlash(path);
		for (GroupServer group : this.groups.values()) {
			if (group.spec().endpoint().equals(normalized)) {
				return group.spec().name();
			}
		}
		return null;
	}

	/**
	 * 分组名 → 该分组挂载的后端服务名（逗号拼接），用于调用明细的 service 字段。
	 */
	public String servicesOfGroup(String groupName) {
		GroupServer group = groupName == null ? null : this.groups.get(groupName);
		if (group == null || group.serviceNames().isEmpty()) {
			return "";
		}
		return String.join(",", group.serviceNames());
	}

	public List<GroupServer> activeGroups() {
		List<GroupServer> list = new ArrayList<>(this.groups.values());
		list.sort(Comparator.comparing(group -> group.spec().name()));
		return list;
	}

	/** 所有分组服务名的并集（兼容管理端旧接口）。 */
	public Set<String> serviceNames() {
		Set<String> names = new LinkedHashSet<>();
		for (GroupServer group : this.groups.values()) {
			names.addAll(group.serviceNames());
		}
		return names;
	}

	/** 内部分组快照，供管理端展示与连接指引。 */
	public List<Map<String, Object>> snapshot() {
		List<Map<String, Object>> rows = new ArrayList<>();
		for (GroupServer group : activeGroups()) {
			Map<String, Object> row = new LinkedHashMap<>();
			GatewayServerSpec spec = group.spec();
			row.put("name", spec.name());
			row.put("endpoint", spec.endpoint());
			row.put("serverName", spec.serverName());
			row.put("serverVersion", spec.serverVersion());
			row.put("serviceNames", group.serviceNames());
			row.put("toolCount", this.toolRegistry.countByGroup(spec.name()));
			rows.add(row);
		}
		return rows;
	}

	@PreDestroy
	public void destroy() {
		synchronized (this.reconcileLock) {
			for (GroupServer group : this.groups.values()) {
				try {
					group.close();
				}
				catch (Exception e) {
					log.warn("关闭分组 [{}] 异常: {}", group.spec().name(), e.getMessage());
				}
			}
			this.groups.clear();
			this.endpointIndex.clear();
		}
		this.closeExecutor.shutdownNow();
	}

}
