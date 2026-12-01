package com.acme.orchestration.reporting.exception;

import static com.acme.orchestration.reporting.exception.ExceptionTestFixtures.properties;
import static com.acme.orchestration.reporting.exception.ExceptionTestFixtures.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.acme.orchestration.reporting.delivery.ReportFile;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ExceptionReportTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 21);
    private static final List<String> RESOLVED = List.of("COMPLETED");

    private final OrderExceptionRepository repository = mock(OrderExceptionRepository.class);
    private final ExceptionReportPdfBuilder pdfBuilder = mock(ExceptionReportPdfBuilder.class);
    private final ExceptionReport report = new ExceptionReport(repository, new ExceptionGrouper(properties()),
            pdfBuilder, properties());

    @Test
    void identity() {
        assertThat(report.reportType()).isEqualTo("EXCEPTION");
        assertThat(report.jobType()).isEqualTo("EXCEPTION_REPORT");
    }

    @Test
    void prepareLoopsResolveChunkUntilZeroAndReturnsTheTotal() {
        when(repository.resolveChunk(RESOLVED, 15)).thenReturn(500, 500, 7, 0);

        assertThat(report.prepare(DAY)).isEqualTo(1007);
        verify(repository, times(4)).resolveChunk(RESOLVED, 15);
    }

    @Test
    void prepareWithNothingToResolveReturnsZero() {
        assertThat(report.prepare(DAY)).isZero();
        verify(repository, times(1)).resolveChunk(RESOLVED, 15);
    }

    @Test
    void produceReturnsOneLazyFilePerCourtTypeAndFips() {
        when(repository.findReportable(RESOLVED)).thenReturn(List.of(
                row("C", "51059", "S-1", "1"), row("C", "51059", "S-2", "2"), row("G", "51001", "S-1", "3")));

        List<ReportFile> files = report.produce(DAY, 2);

        assertThat(files).extracting(ReportFile::getGroupKey).containsExactly("C-51059", "G-51001");
        assertThat(files).extracting(ReportFile::getItemCount).containsExactly(2, 1);
        assertThat(files.get(0).getGroupAttributes()).containsExactly(Map.entry("courtTypeCode", "C"),
                Map.entry("fipsCode", "51059"));
        verifyNoInteractions(pdfBuilder);

        when(pdfBuilder.build(any(), eq(DAY), eq(2))).thenReturn(new byte[] {1, 2});
        assertThat(files.get(0).render()).containsExactly(1, 2);
        var group = ArgumentCaptor.forClass(ReportGroup.class);
        verify(pdfBuilder).build(group.capture(), eq(DAY), eq(2));
        assertThat(group.getValue().getCourtTypeCode()).isEqualTo("C");
        assertThat(group.getValue().getFipsCode()).isEqualTo("51059");
        assertThat(group.getValue().exceptionCount()).isEqualTo(2);
    }

    @Test
    void produceWithNoRowsReturnsNoFiles() {
        assertThat(report.produce(DAY, 1)).isEmpty();
    }
}
