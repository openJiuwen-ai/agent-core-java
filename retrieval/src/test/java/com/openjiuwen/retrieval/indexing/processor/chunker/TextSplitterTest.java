/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.retrieval.indexing.processor.chunker;

import com.openjiuwen.core.retrieval.common.Document;
import com.openjiuwen.retrieval.common.TextChunk;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mirrors Python's tests in
 * {@code tests/unit_tests/core/retrieval/indexing/processor/chunker/test_text_splitter.py}.
 */
class TextSplitterTest {

    @Test
    void textSplitterIsAbstract() {
        assertTrue(Modifier.isAbstract(TextSplitter.class.getModifiers()));
    }

    @Test
    void charSplitterInitializesWithDefaultsAndCustomValues() {
        CharSplitter defaults = new CharSplitter();
        CharSplitter custom = new CharSplitter(512, 50);

        assertEquals(200, defaults.getChunkSize());
        assertEquals(40, defaults.getChunkOverlap());
        assertEquals(512, custom.getChunkSize());
        assertEquals(50, custom.getChunkOverlap());
    }

    @Test
    void charSplitterInitializesWithDefaults() {
        CharSplitter splitter = new CharSplitter();

        assertEquals(200, splitter.getChunkSize());
        assertEquals(40, splitter.getChunkOverlap());
    }

    @Test
    void charSplitterInitializesWithCustomValues() {
        CharSplitter splitter = new CharSplitter(512, 50);

        assertEquals(512, splitter.getChunkSize());
        assertEquals(50, splitter.getChunkOverlap());
    }

    @Test
    void charSplitterAdjustsInvalidSizesAndOverlap() {
        assertTrue(new CharSplitter(100, 150).getChunkOverlap() < 100);
        assertTrue(new CharSplitter(100, -10).getChunkOverlap() >= 0);
        assertTrue(new CharSplitter(0, null).getChunkSize() >= 1);
    }

    @Test
    void charSplitterAdjustsOverlapLargerThanChunkSize() {
        CharSplitter splitter = new CharSplitter(100, 150);

        assertTrue(splitter.getChunkOverlap() < splitter.getChunkSize());
    }

    @Test
    void charSplitterClampsNegativeOverlap() {
        CharSplitter splitter = new CharSplitter(100, -10);

        assertTrue(splitter.getChunkOverlap() >= 0);
    }

    @Test
    void charSplitterUsesMinimumChunkSize() {
        CharSplitter splitter = new CharSplitter(0, null);

        assertTrue(splitter.getChunkSize() >= 1);
    }

    @Test
    void charSplitterSplitsShortAndLongText() {
        CharSplitter shortSplitter = new CharSplitter(100, 10);
        List<TextChunk> shortChunks = shortSplitter.split(new Document("doc_1", "Short text"));

        assertEquals(1, shortChunks.size());
        assertEquals("Short text", shortChunks.get(0).getText());
        assertEquals("doc_1", shortChunks.get(0).getDocId());

        CharSplitter longSplitter = new CharSplitter(10, 2);
        List<TextChunk> longChunks = longSplitter.split(new Document(
                "doc_1",
                "This is a longer text that needs to be split into multiple chunks"
        ));

        assertTrue(longChunks.size() > 1);
        assertTrue(longChunks.stream().allMatch(chunk -> "doc_1".equals(chunk.getDocId())));
    }

    @Test
    void charSplitterSplitsShortText() {
        CharSplitter splitter = new CharSplitter(100, 10);
        List<TextChunk> chunks = splitter.split(new Document("doc_1", "Short text"));

        assertEquals(1, chunks.size());
        assertEquals("Short text", chunks.get(0).getText());
        assertEquals("doc_1", chunks.get(0).getDocId());
    }

    @Test
    void charSplitterSplitsLongText() {
        CharSplitter splitter = new CharSplitter(10, 2);
        List<TextChunk> chunks = splitter.split(new Document(
                "doc_1",
                "This is a longer text that needs to be split into multiple chunks"
        ));

        assertTrue(chunks.size() > 1);
        assertTrue(chunks.stream().allMatch(chunk -> "doc_1".equals(chunk.getDocId())));
    }

    @Test
    void charSplitterKeepsOverlapAndMetadata() {
        CharSplitter splitter = new CharSplitter(10, 3);
        List<TextChunk> chunks = splitter.split(new Document(
                "doc_1",
                "This is a test text for splitting",
                Map.of("source", "test", "author", "test_author")
        ));

        assertTrue(chunks.size() > 1);
        assertEquals(chunks.get(0).getText().substring(chunks.get(0).getText().length() - 3),
                chunks.get(1).getText().substring(0, 3));
        assertTrue(chunks.stream().allMatch(chunk -> "test".equals(chunk.getMetadata().get("source"))));
    }

    @Test
    void charSplitterPreservesMetadata() {
        CharSplitter splitter = new CharSplitter(10, 2);
        List<TextChunk> chunks = splitter.split(new Document(
                "doc_1",
                "This is a test",
                Map.of("source", "test", "author", "test_author")
        ));

        assertFalse(chunks.isEmpty());
        assertTrue(chunks.stream().allMatch(chunk -> "test".equals(chunk.getMetadata().get("source"))));
    }

    @Test
    void indexSentenceSplitterUsesTokenizerMaxLengthAndDefaultOverlap() {
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(new TokenizeOnly(), null, null, null, "en");

        assertEquals(512, splitter.getChunkSize());
        assertEquals(102, splitter.getChunkOverlap());
    }

    @Test
    void indexSentenceSplitterRespectsExplicitZeroOverlap() {
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(new TokenizeOnly(), 10, 0, null, "en");

        assertEquals(10, splitter.getChunkSize());
        assertEquals(0, splitter.getChunkOverlap());
    }

    @Test
    void indexSentenceSplitterZeroOverlapProducesNonOverlappingChunks() {
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(new TokenizeOnly(), 10, 0, null, "en");
        String text = "one two three four five six seven eight nine ten eleven twelve thirteen fourteen";
        List<TextChunk> chunks = splitter.split(new Document("doc_1", text));

        assertEquals(2, chunks.size());
        assertEquals("one two three four five six seven eight nine ten", chunks.get(0).getText());
        assertEquals("eleven twelve thirteen fourteen", chunks.get(1).getText());
    }

    @Test
    void indexSentenceSplitterResolvesChunkSizeAndSplitsDocument() {
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(new TokenizeOnly(), 64, 8, null, "en");
        List<TextChunk> chunks = splitter.split(new Document("doc_1", "This is a test. This is another test."));

        assertFalse(chunks.isEmpty());
        assertTrue(chunks.stream().allMatch(chunk -> "doc_1".equals(chunk.getDocId())));
    }

    @Test
    void indexSentenceSplitterConvertsTextChunkToDocument() {
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(new TokenizeOnly(), 64, 8, null, "en");
        TextChunk chunk = new TextChunk("chunk_1", "This is a test.", "doc_1", Map.of("k", "v"));

        List<TextChunk> chunks = splitter.split(chunk);

        assertEquals(1, chunks.size());
        assertEquals("doc_1", chunks.get(0).getDocId());
        assertEquals("v", chunks.get(0).getMetadata().get("k"));
    }

    @Test
    void indexSentenceSplitterLongSingleSentenceUsesDecodeAndPreservesCoverage() {
        String longSentence = String.join(" ", java.util.stream.IntStream.range(0, 30)
                .mapToObj(index -> "w" + index)
                .toList());
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(new DecodeTokenizer(), 8, 2, null, "en");

        List<TextChunk> chunks = splitter.split(new Document("doc_long", longSentence, Map.of("k", "v")));

        assertTrue(chunks.size() > 1);
        assertTrue(chunks.stream().allMatch(chunk -> "doc_long".equals(chunk.getDocId())));
        assertTrue(chunks.stream().allMatch(chunk -> "v".equals(chunk.getMetadata().get("k"))));
        Set<String> covered = new HashSet<>();
        for (TextChunk chunk : chunks) {
            covered.addAll(List.of(chunk.getText().split("\\s+")));
        }
        assertEquals(new HashSet<>(List.of(longSentence.split("\\s+"))), covered);
    }

    @Test
    void indexSentenceSplitterKeepsShortSentenceAfterLongSentenceSeparate() {
        StringBuilder longSentence = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            longSentence.append("longword").append(i).append(' ');
        }
        longSentence.append(". short tail.");
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(null, 10, 2, null, "en");

        List<String> chunks = splitter.splitText(longSentence.toString());

        assertEquals(4, chunks.size());
        assertEquals("longword16 longword17 longword18 longword19 .", chunks.get(2));
        assertEquals("short tail.", chunks.get(3));
    }

    @Test
    void indexSentenceSplitterShortSentenceBeforeLongSentenceProducesNoDuplicateChunk() {
        // 「短句在前 + 超长句在后」：flush 短句窗口后必须清空，避免收尾时重复产出短句为幽灵 chunk。
        StringBuilder longSentence = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            longSentence.append("w").append(i).append(' ');
        }
        longSentence.append('.');
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(null, 10, 2, null, "en");

        List<String> chunks = splitter.splitText("Alpha beta. " + longSentence);

        assertEquals(4, chunks.size());
        assertEquals("Alpha beta.", chunks.get(0));
        // 首尾不应出现重复的短句内容（幽灵 chunk）
        assertEquals(1, chunks.stream().filter(c -> "Alpha beta.".equals(c)).count());
    }

    @Test
    void indexSentenceSplitterDetectsChineseInMixedText() {
        // 显式传 overlap=1（而非 0），使 step=4、15 字符稳定切成 4 块，
        // 避免依赖构造函数把 chunk_overlap=0 回退为 chunkSize/5 的旧行为。
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(null, 5, 1, null, "auto");

        List<String> chunks = splitter.splitText("abcdefghijklmn中");

        assertEquals(4, chunks.size());
        assertEquals("abcde", chunks.get(0));
        assertEquals("mn中", chunks.get(3));
    }

    @Test
    void indexSentenceSplitterDetectsChineseByFullwidthPunctuation() {
        IndexSentenceSplitter splitter = new IndexSentenceSplitter(null, 3, 0, null, "auto");

        List<String> chunks = splitter.splitText("Latin only here？？！！");

        assertTrue(chunks.size() > 1);
    }

    private static final class TokenizeOnly implements IndexSentenceSplitter.TokenCodec {

        @Override
        public List<String> encode(String text, int maxLength) {
            return List.of(text.split("\\s+"));
        }

        @Override
        public boolean canDecode() {
            return false;
        }

        @Override
        public Integer maxTokenLength() {
            return 512;
        }
    }

    private static final class DecodeTokenizer implements IndexSentenceSplitter.TokenCodec {

        @Override
        public List<String> encode(String text, int maxLength) {
            return List.of(text.split("\\s+"));
        }

        @Override
        public String decode(List<String> tokens) {
            return String.join(" ", tokens);
        }

        @Override
        public Integer maxTokenLength() {
            return 1024;
        }
    }
}
