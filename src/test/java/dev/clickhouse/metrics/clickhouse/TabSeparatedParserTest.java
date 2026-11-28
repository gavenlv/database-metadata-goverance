package dev.clickhouse.metrics.clickhouse;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TabSeparatedParserTest {

    @Test
    void returnsEmptyResultForEmptyBody() {
        assertThat(TabSeparatedParser.parse("")).isEmpty();
        assertThat(TabSeparatedParser.parse(null)).isEmpty();
    }

    @Test
    void parsesRowsAndPreservesBlankFields() {
        List<List<String>> rows = TabSeparatedParser.parse("a\tb\t\nc\td\te\n");

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsExactly("a", "b", "");
        assertThat(rows.get(1)).containsExactly("c", "d", "e");
    }

    @Test
    void parsesTheLastRowWithoutTrailingNewline() {
        List<List<String>> rows = TabSeparatedParser.parse("x\ty");

        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).containsExactly("x", "y");
    }

    @Test
    void unescapesClickHouseTabSeparatedSequences() {
        List<List<String>> rows =
                TabSeparatedParser.parse("a\\tb\tc\\nd\te\\\\f\tg\\'h\t\\N\n");

        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).containsExactly("a\tb", "c\nd", "e\\f", "g'h", "\\N");
    }

    @Test
    void keepsUnknownEscapesIntact() {
        List<List<String>> rows = TabSeparatedParser.parse("a\\xb\n");

        assertThat(rows.getFirst()).containsExactly("a\\xb");
    }
}
