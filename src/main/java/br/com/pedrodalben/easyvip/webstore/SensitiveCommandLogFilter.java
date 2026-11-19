package br.com.pedrodalben.easyvip.webstore;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.filter.AbstractFilter;
import org.apache.logging.log4j.core.filter.AbstractFilterable;
import org.apache.logging.log4j.core.impl.Log4jContextFactory;
import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import java.util.*;
import java.util.regex.Pattern;

/** Filter formatted events at the native appenders, including parameterized command logs. */
public final class SensitiveCommandLogFilter {
    private static final Pattern COMMAND = Pattern.compile("(?i)/(?:[a-z0-9_.-]+:)?(?:(?:easyvip|evip)\\s+(?:email|use|activate)|usekey|activate|vip)\\s+");
    private static final Pattern SHOP_ARGUMENT = Pattern.compile("(?i)/(?:[a-z0-9_.-]+:)?(?:easyvip|evip)\\s+([a-z][a-z0-9_-]*)\\s+");
    private static final Set<AbstractFilterable> TARGETS = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final AbstractFilter FILTER = new AbstractFilter() {
        @Override public Result filter(LogEvent event) {
            return event.getMessage() != null && sensitive(event.getMessage().getFormattedMessage()) ? Result.DENY : Result.NEUTRAL;
        }
    };

    private SensitiveCommandLogFilter() {}
    public static boolean sensitive(String message) {
        if (message == null) return false;
        if (COMMAND.matcher(message).find()) return true;
        var matcher = SHOP_ARGUMENT.matcher(message);
        while (matcher.find()) {
            if ("email".equals(EasyVipConfig.webstore.resolveShopCommand(matcher.group(1)))) return true;
        }
        return false;
    }

    public static synchronized boolean install() {
        if (!TARGETS.isEmpty()) return true;
        if (!(LogManager.getFactory() instanceof Log4jContextFactory factory)) return false;
        LogManager.getContext(false);
        FILTER.start();
        for (var context : factory.getSelector().getLoggerContexts()) {
            var configuration = context.getConfiguration();
            TARGETS.add(configuration.getRootLogger());
            for (var appender : configuration.getAppenders().values()) if (appender instanceof AbstractFilterable target) TARGETS.add(target);
        }
        for (var target : TARGETS) target.addFilter(FILTER);
        return !TARGETS.isEmpty();
    }

    public static synchronized void remove() {
        for (var target : TARGETS) target.removeFilter(FILTER);
        TARGETS.clear(); FILTER.stop();
    }
}
