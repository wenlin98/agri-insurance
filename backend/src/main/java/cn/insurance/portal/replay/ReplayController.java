package cn.insurance.portal.replay;

import cn.insurance.portal.SessionOrders;
import cn.insurance.portal.service.OrderAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.regex.Pattern;

import static org.springframework.http.HttpStatus.*;

/** The H5 writer and the server-side reader have separate credentials. */
@RestController
@ConditionalOnProperty(name = "app.replay.enabled", havingValue = "true")
public class ReplayController {
    private static final String ORDERS = "/api/v1/replay/orders";
    private static final String CHUNKS = ORDERS + "/{orderId}/traces/{traceId}/chunks";
    private static final Pattern UUID_V4 = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

    private final ReplayStore store;
    private final ReplayDecoder decoder;
    private final OrderAccess access;
    private final String appId;
    private final String origin;
    private final byte[] reader;

    public ReplayController(ReplayStore store, ReplayDecoder decoder, OrderAccess access,
            @Value("${app.replay.app-id}") String appId,
            @Value("${app.replay.origin}") String origin,
            @Value("${app.replay.reader-token}") String token) {
        if (!appId.matches("[A-Za-z0-9_.-]{1,128}") || !token.matches("[a-zA-Z0-9._~+/-]{32,256}={0,2}"))
            throw new IllegalStateException("请配置回溯应用编码和独立的后台查询凭据");
        URI site = URI.create(origin);
        if (site.getHost() == null || site.getUserInfo() != null || !site.getRawPath().isEmpty()
                || site.getRawQuery() != null || site.getRawFragment() != null
                || !("https".equals(site.getScheme())
                    || ("http".equals(site.getScheme()) && "127.0.0.1".equals(site.getHost()))))
            throw new IllegalStateException("回溯来源须为 HTTPS 站点或本机测试地址，不能带路径");
        this.store = store;
        this.decoder = decoder;
        this.access = access;
        this.appId = appId;
        this.origin = origin;
        this.reader = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    @ModelAttribute
    void protect(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        if ("POST".equals(request.getMethod())) {
            if (!origin.equals(request.getHeader("Origin"))) throw new ResponseStatusException(FORBIDDEN);
            if (request.getSession(false) == null) throw new ResponseStatusException(UNAUTHORIZED);
            return;
        }
        var headers = request.getHeaders("Authorization");
        if (!headers.hasMoreElements() ||
                !MessageDigest.isEqual(reader, headers.nextElement().getBytes(StandardCharsets.UTF_8))
                || headers.hasMoreElements()) {
            response.setHeader("WWW-Authenticate", "Bearer");
            throw new ResponseStatusException(UNAUTHORIZED);
        }
    }

    @PostMapping("/v1/replay/chunks")
    @ResponseStatus(NO_CONTENT)
    public void upload(HttpServletRequest request) {
        var chunk = decoder.decode(request, appId);
        String id;
        try {
            id = access.internalId(chunk.orderId());
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode() != NOT_FOUND) throw ex;
            throw new ResponseStatusException(FORBIDDEN);
        }
        var session = request.getSession(false);
        if (session == null || !SessionOrders.owns(session, id)) throw new ResponseStatusException(FORBIDDEN);
        store.save(Long.parseLong(id), chunk);
    }

    @GetMapping(ORDERS)
    public List<ReplayStore.OrderSummary> recent(@RequestParam(defaultValue = "50") int limit) {
        return store.recent(appId, boundedLimit(limit));
    }

    @GetMapping(ORDERS + "/{orderId}")
    public ReplayStore.OrderDetail detail(@PathVariable String orderId) {
        return store.detail(appId, uuid(orderId));
    }

    @GetMapping(CHUNKS)
    public ReplayStore.ChunkPage chunks(@PathVariable String orderId, @PathVariable String traceId,
            @RequestParam(defaultValue = "0") long after, @RequestParam long through,
            @RequestParam(defaultValue = "100") int limit) {
        if (after < 0 || through < 1 || after > through) throw new ResponseStatusException(BAD_REQUEST);
        return store.page(appId, uuid(orderId), uuid(traceId), after, through, boundedLimit(limit));
    }

    @GetMapping(CHUNKS + "/{id}")
    public ResponseEntity<byte[]> download(@PathVariable String orderId, @PathVariable String traceId,
            @PathVariable long id) {
        if (id < 1) throw new ResponseStatusException(BAD_REQUEST);
        var chunk = store.raw(appId, uuid(orderId), uuid(traceId), id);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(chunk.contentType()))
                .contentLength(chunk.body().length).body(chunk.body());
    }

    private static int boundedLimit(int limit) {
        if (limit < 1 || limit > 100) throw new ResponseStatusException(BAD_REQUEST);
        return limit;
    }

    private static String uuid(String value) {
        if (!UUID_V4.matcher(value).matches()) throw new ResponseStatusException(BAD_REQUEST);
        return value;
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Void> error(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).build();
    }
}
