package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import hudson.util.FormValidation;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * @author Martin Mosegaard Amdisen
 */
class HttpRequestDescriptorImplTest {

    private static final List<Integer> DEFAULT_VALID_RESPONSE_CODES_RANGE = streamToList(IntStream.rangeClosed(100, 399));

    @Test
    void parseToRangeShouldHandleEmptyString() {
        String value = "";
        List<IntStream> ranges = HttpRequest.DescriptorImpl.parseToRange(value);
        assertEquals(1, ranges.size());
        assertEquals(DEFAULT_VALID_RESPONSE_CODES_RANGE, streamToList(ranges.get(0)));
    }

    @Test
    void parseToRangeShouldHandleNull() {
        String value = null;
        List<IntStream> ranges = HttpRequest.DescriptorImpl.parseToRange(value);
        assertEquals(1, ranges.size());
        assertEquals(DEFAULT_VALID_RESPONSE_CODES_RANGE, streamToList(ranges.get(0)));
    }

    @Test
    void parseToRangeShouldTreatWhitespaceAsEmpty() {
        List<IntStream> ranges = HttpRequest.DescriptorImpl.parseToRange(" \t ");
        assertEquals(1, ranges.size());
        assertEquals(DEFAULT_VALID_RESPONSE_CODES_RANGE, streamToList(ranges.get(0)));
    }

    @Test
    void parseToRangeShouldAcceptWhitespaceAroundEndpoints() {
        List<IntStream> ranges = HttpRequest.DescriptorImpl.parseToRange(" 201, 300 : 302 , 404 ");
        assertEquals(List.of(List.of(201), List.of(300, 301, 302), List.of(404)),
                ranges.stream().map(HttpRequestDescriptorImplTest::streamToList).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {":", "200:", ",", "200::", "200:300:", ":200", "300:200", "200,,300"})
    void rejectsMalformedResponseCodes(String value) {
        assertEquals(FormValidation.Kind.ERROR, HttpRequest.DescriptorImpl.checkValidResponseCodes(value).kind);
        assertThrows(IllegalArgumentException.class, () -> HttpRequest.DescriptorImpl.parseToRange(value));
    }

    @Test
    void preservesExistingTrailingCommaBehavior() {
        List<IntStream> ranges = HttpRequest.DescriptorImpl.parseToRange("200,201:202,");
        assertEquals(List.of(List.of(200), List.of(201, 202)),
                ranges.stream().map(HttpRequestDescriptorImplTest::streamToList).toList());
    }

    private static List<Integer> streamToList(IntStream stream) {
        return stream.boxed().toList();
    }
}
