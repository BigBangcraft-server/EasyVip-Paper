package br.com.pedrodalben.easyvip.webstore;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.apache.logging.log4j.message.ParameterizedMessage;
import org.junit.jupiter.api.Test;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.junit.jupiter.api.Assertions.*;

class SensitiveCommandLogFilterTest {
    @Test void removesActualParameterizedCommandEventsWithoutDroppingOrdinaryLogs() {
        var messages = new CopyOnWriteArrayList<String>();
        var context = (LoggerContext) LogManager.getContext(false);
        var configuration = context.getConfiguration();
        var appender = new AbstractAppender("EasyVipShopPrivacyTest", null, PatternLayout.createDefaultLayout(), false, Property.EMPTY_ARRAY) {
            @Override public void append(LogEvent event) { messages.add(event.getMessage().getFormattedMessage()); }
        };
        appender.start(); configuration.addAppender(appender);
        configuration.getRootLogger().addAppender(appender, Level.ALL, null); context.updateLoggers();
        try {
            assertTrue(SensitiveCommandLogFilter.install());
            var logger = LogManager.getLogger("EasyVipShopPrivacyTest");
            logger.error("{} issued server command: {}", "SyntheticPlayer", "/easyvip email hidden@example.invalid");
            logger.error(new ParameterizedMessage("command {}", "/easyvip:easyvip use HIDDEN-SYNTHETIC-CODE"));
            logger.error("command {}", "/evip email hidden@example.invalid");
            logger.error("visible-safe-message");
            assertEquals(java.util.List.of("visible-safe-message"), messages);
        } finally {
            SensitiveCommandLogFilter.remove(); configuration.getRootLogger().removeAppender(appender.getName()); appender.stop(); context.updateLoggers();
        }
    }
}
