package com.acme.orchestration.reporting.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import javax.jms.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

class ReportTriggerListenerTest {

    private final ReportRunService runService = mock(ReportRunService.class);
    private final ReportDefinition exception = definition("EXCEPTION", "EXCEPTION_REPORT");
    private final ReportDefinition other = definition("TEST", "TEST_REPORT");
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(ReportTriggerListener.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
    }

    @Test
    void routesJobTypeToItsReport() throws Exception {
        var listener = new ReportTriggerListener(List.of(exception, other), runService);

        listener.onTrigger(trigger("TEST_REPORT", true));
        listener.onTrigger(trigger("EXCEPTION_REPORT", false));

        verify(runService).run(other, true);
        verify(runService).run(exception, false);
    }

    @Test
    void unknownJobTypeIsLoggedAndIgnored() throws Exception {
        var listener = new ReportTriggerListener(List.of(exception), runService);

        listener.onTrigger(trigger("NOPE", false));
        listener.onTrigger(trigger(null, false));

        verify(runService, never()).run(any(), anyBoolean());
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "event=RPT_TRIGGER_IGNORED reportType=unknown jobType=NOPE reason=unknownJobType",
                "event=RPT_TRIGGER_IGNORED reportType=unknown jobType=null reason=unknownJobType");
    }

    @Test
    void duplicateJobTypeFailsStartup() {
        assertThatThrownBy(() -> new ReportTriggerListener(
                List.of(exception, definition("OTHER", "EXCEPTION_REPORT")), runService))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("EXCEPTION_REPORT");
    }

    @Test
    void duplicateReportTypeFailsStartup() {
        assertThatThrownBy(() -> new ReportTriggerListener(
                List.of(exception, definition("EXCEPTION", "OTHER_JOB")), runService))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("reportType: EXCEPTION");
    }

    @Test
    void runFailurePropagatesSoTheTriggerRollsBack() throws Exception {
        var listener = new ReportTriggerListener(List.of(exception), runService);
        doThrow(new DataAccessResourceFailureException("db down")).when(runService).run(exception, false);

        assertThatThrownBy(() -> listener.onTrigger(trigger("EXCEPTION_REPORT", false)))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    private static ReportDefinition definition(String reportType, String jobType) {
        ReportDefinition definition = mock(ReportDefinition.class);
        when(definition.reportType()).thenReturn(reportType);
        when(definition.jobType()).thenReturn(jobType);
        return definition;
    }

    private static Message trigger(String jobType, boolean redelivered) throws Exception {
        Message message = mock(Message.class);
        when(message.getStringProperty("jobType")).thenReturn(jobType);
        when(message.getJMSRedelivered()).thenReturn(redelivered);
        return message;
    }
}
