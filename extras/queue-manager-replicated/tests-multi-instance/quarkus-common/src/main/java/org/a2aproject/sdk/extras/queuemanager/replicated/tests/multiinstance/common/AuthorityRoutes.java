package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common;

import java.util.function.Supplier;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common.AuthorityContentionDriver.ClaimJson;

/**
 * Fixture-only node-internal surface of the Phase 5 authority drivers, next to the existing {@code /phase3} admin
 * routes. Every route drives the production JPA claim seam through {@link AuthorityContentionDriver} inside this real
 * packaged node. None of these routes is a public A2A entry point, none delivers task input and none substitutes for
 * public message delivery: the T03a plan explicitly allows a test-only barrier/control to call the production claim
 * seam directly.
 */
@ApplicationScoped
public class AuthorityRoutes {

    @Inject
    AuthorityContentionDriver driver;

    void routes(@Observes Router router) {
        router.get("/phase5/authority/schema").blockingHandler(ctx -> json(ctx, driver::schemaInstalled));
        router.post("/phase5/authority/contend").blockingHandler(ctx -> {
            String task = param(ctx, "task");
            String owner = param(ctx, "owner");
            String mode = param(ctx, "mode");
            long leaseSeconds = Long.parseLong(param(ctx, "leaseSeconds"));
            String hold = ctx.request().getParam("hold");
            json(ctx, () -> driver.contendAsync(task, owner, mode, leaseSeconds, hold));
        });
        router.get("/phase5/authority/result").blockingHandler(
                ctx -> json(ctx, () -> driver.result(param(ctx, "call"))));
        router.get("/phase5/authority/current").blockingHandler(ctx -> json(ctx, () -> driver.current(param(ctx, "task"))));
        router.post("/phase5/authority/validate").blockingHandler(
                ctx -> json(ctx, () -> driver.validate(claimOf(ctx))));
        router.post("/phase5/authority/renew").blockingHandler(ctx -> {
            ClaimJson claim = claimOf(ctx);
            long leaseSeconds = Long.parseLong(param(ctx, "leaseSeconds"));
            json(ctx, () -> driver.renew(claim, leaseSeconds));
        });
        router.post("/phase5/authority/release").blockingHandler(
                ctx -> json(ctx, () -> driver.release(claimOf(ctx))));
    }

    private static ClaimJson claimOf(RoutingContext ctx) {
        return new ClaimJson(param(ctx, "task"), param(ctx, "owner"), param(ctx, "mode"),
                Long.parseLong(param(ctx, "epoch")), param(ctx, "expiresAt"));
    }

    private static String param(RoutingContext ctx, String name) {
        String value = ctx.request().getParam(name);
        if (value == null) {
            throw new IllegalArgumentException("missing parameter " + name);
        }
        return value;
    }

    private static void json(RoutingContext ctx, Supplier<String> body) {
        try {
            ctx.response().putHeader("Content-Type", "application/json").end(body.get());
        } catch (RuntimeException e) {
            ctx.response().setStatusCode(500).end(String.valueOf(e).replace('"', '\''));
        }
    }
}
