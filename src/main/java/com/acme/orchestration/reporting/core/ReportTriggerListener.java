package com.acme.orchestration.reporting.core;

import com.acme.orchestration.reporting.support.LogEvents;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.jms.JMSException;
import javax.jms.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.stereotype.Component;

/** Routes each trigger to the report its jobType names, in the transacted trigger session. FR-1, FR-11 */
@Component
class ReportTriggerListener {

    private static final Logger log = LoggerFactory.getLogger(ReportTriggerListener.class);

    static final String JOB_TYPE_PROPERTY = "jobType";

    private final Map<String, ReportDefinition> definitionsByJobType;
    private final ReportRunService runService;

    /** Fails startup when two reports share a job type or a report type. */
    ReportTriggerListener(List<ReportDefinition> definitions, ReportRunService runService) {
        var byJobType = new LinkedHashMap<String, ReportDefinition>();
        var reportTypes = new HashSet<String>();
        for (ReportDefinition definition : definitions) {
            if (byJobType.putIfAbsent(definition.jobType(), definition) != null) {
                throw new IllegalStateException("Duplicate report jobType: " + definition.jobType());
            }
            if (!reportTypes.add(definition.reportType())) {
                throw new IllegalStateException("Duplicate reportType: " + definition.reportType());
            }
        }
        this.definitionsByJobType = Collections.unmodifiableMap(byJobType);
        this.runService = runService;
    }

    /** No try/catch: an exception before a run row is secured rolls the trigger back for redelivery. */
    @JmsListener(destination = "${reporting.jms.trigger-queue}", selector = "${reporting.jms.generate-selector}",
            containerFactory = "reportTriggerContainerFactory")
    void onTrigger(Message message) throws JMSException {
        String jobType = message.getStringProperty(JOB_TYPE_PROPERTY);
        ReportDefinition definition = jobType == null ? null : definitionsByJobType.get(jobType);
        if (definition == null) {
            log.info("event={} reportType={} jobType={} reason=unknownJobType", LogEvents.RPT_TRIGGER_IGNORED,
                    "unknown", jobType);
            return;
        }
        runService.run(definition, message.getJMSRedelivered());
    }
}
