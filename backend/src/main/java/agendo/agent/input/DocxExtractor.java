package agendo.agent.input;

import agendo.common.contract.PhasePorts.SourceFragment;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.exceptions.OpenXML4JRuntimeException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.util.ZipFileZipEntrySource;
import org.apache.poi.poifs.filesystem.FileMagic;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.xmlbeans.XmlRuntimeException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.zip.CRC32;

import static agendo.agent.input.DocumentExtractionException.Reason.*;

final class DocxExtractor {
    static final String MEDIA_TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String MAIN_PART_TYPE = MEDIA_TYPE + ".main+xml";
    private static final int MAX_EXPANDED_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ARCHIVE_ENTRIES = 1_000;
    private static final int MAX_BODY_ELEMENTS = 2_000;
    private static final int MAX_TEXT_CODE_POINTS = 50_000;
    private static final int MAX_TABLE_ROWS = 200;
    private static final int MAX_TABLE_COLUMNS = 20;

    private DocxExtractor() {}

    static List<SourceFragment> extract(byte[] bytes, Runnable checkDeadline) throws IOException {
        checkFormat(bytes);
        try (var zip = ZipFile.builder().setSeekableByteChannel(new SeekableInMemoryByteChannel(bytes)).get()) {
            checkArchive(zip, checkDeadline);
            try (var parts = new ZipFileZipEntrySource(zip)) {
                OPCPackage documentPackage = OPCPackage.open(parts);
                try {
                    checkWordPackage(documentPackage);
                    return readBody(new XWPFDocument(documentPackage), checkDeadline);
                } finally {
                    documentPackage.revert();
                }
            }
        } catch (InvalidFormatException | OpenXML4JRuntimeException | POIXMLException | XmlRuntimeException ex) {
            throw new DocumentExtractionException(MALFORMED, "Word 文档已损坏或内容不完整。", ex);
        }
    }

    private static void checkFormat(byte[] bytes) throws IOException {
        FileMagic signature = FileMagic.valueOf(bytes);
        if (signature == FileMagic.OLE2) {
            try (var officeFile = new POIFSFileSystem(new ByteArrayInputStream(bytes))) {
                if (officeFile.getRoot().hasEntry("EncryptedPackage")) {
                    throw new DocumentExtractionException(ENCRYPTED, "请移除文件密码后重新上传。");
                }
            }
        }
        if (signature != FileMagic.OOXML) {
            throw new DocumentExtractionException(UNSUPPORTED_TYPE, "文件内容与 DOCX 格式不符。");
        }
    }

    private static void checkArchive(ZipFile zip, Runnable checkDeadline) throws IOException {
        var names = new HashSet<String>();
        byte[] buffer = new byte[8192];
        long total = 0;
        var entries = zip.getEntries();
        while (entries.hasMoreElements()) {
            checkDeadline.run();
            var entry = entries.nextElement();
            String name = entry.getName().toLowerCase(Locale.ROOT);
            if (name.endsWith("/vbaproject.bin")) {
                throw new DocumentExtractionException(UNSAFE_CONTENT, "请移除 Word 文档中的宏后重新上传。");
            }
            if (!names.add(name)) {
                throw new DocumentExtractionException(MALFORMED, "Word 文档包含重复内容，无法解析。");
            }
            if (names.size() > MAX_ARCHIVE_ENTRIES || entry.getSize() > MAX_EXPANDED_BYTES - total) {
                throw expandedLimit();
            }
            if (entry.isDirectory()) {
                continue;
            }
            var checksum = new CRC32();
            long expanded = 0;
            try (var content = zip.getInputStream(entry)) {
                int count;
                while ((count = content.read(buffer)) != -1) {
                    checkDeadline.run();
                    total += count;
                    expanded += count;
                    if (total > MAX_EXPANDED_BYTES) {
                        throw expandedLimit();
                    }
                    checksum.update(buffer, 0, count);
                }
            }
            if (expanded != entry.getSize() || checksum.getValue() != entry.getCrc()) {
                throw new DocumentExtractionException(MALFORMED, "Word 文档已损坏或内容不完整。");
            }
        }
    }

    private static DocumentExtractionException expandedLimit() {
        return new DocumentExtractionException(SIZE_LIMIT, "Word 文档解压后的内容过大，请缩小文件后重试。");
    }

    private static void checkWordPackage(OPCPackage documentPackage) throws InvalidFormatException {
        for (var part : documentPackage.getParts()) {
            String type = part.getContentType().toLowerCase(Locale.ROOT);
            if (type.contains("macroenabled") || type.equals("application/vnd.ms-office.vbaproject")) {
                throw new DocumentExtractionException(UNSAFE_CONTENT, "请移除 Word 文档中的宏后重新上传。");
            }
        }
        if (documentPackage.getPartsByContentType(MAIN_PART_TYPE).size() != 1) {
            throw new DocumentExtractionException(UNSUPPORTED_TYPE, "文件内容与 DOCX 格式不符。");
        }
    }

    private static List<SourceFragment> readBody(XWPFDocument document, Runnable checkDeadline) {
        var body = new DocumentBody();
        int paragraphNumber = 0;
        int tableNumber = 0;
        for (var element : document.getBodyElements()) {
            checkDeadline.run();
            if (element instanceof XWPFParagraph paragraph) {
                body.addElement();
                body.append("第" + (++paragraphNumber) + "段", paragraph.getText());
            } else if (element instanceof XWPFTable table) {
                appendTable(body, ++tableNumber, table, checkDeadline);
            }
        }
        return body.fragments;
    }

    private static void appendTable(DocumentBody body, int tableNumber, XWPFTable table,
                                    Runnable checkDeadline) {
        if (table.getNumberOfRows() > MAX_TABLE_ROWS) {
            throw new DocumentExtractionException(SIZE_LIMIT, "Word 表格不能超过 200 行。");
        }
        var grid = table.getCTTbl().getTblGrid();
        if (grid != null && grid.sizeOfGridColArray() > MAX_TABLE_COLUMNS) {
            throw columnsLimit();
        }
        int rowNumber = 0;
        for (var row : table.getRows()) {
            checkDeadline.run();
            body.addElement();
            rowNumber++;
            int columnNumber = 1;
            for (XWPFTableCell cell : row.getTableCells()) {
                int span = columnSpan(cell);
                if (columnNumber + span - 1 > MAX_TABLE_COLUMNS) {
                    throw columnsLimit();
                }
                if (!cell.getTables().isEmpty()) {
                    throw new DocumentExtractionException(UNSUPPORTED_TYPE, "请将 Word 中的嵌套表格拆开后重新上传。");
                }
                String text = cell.getParagraphs().stream().map(XWPFParagraph::getText)
                        .collect(Collectors.joining("\n"));
                body.append("第" + tableNumber + "个表格第" + rowNumber + "行第" + columnNumber + "列", text);
                columnNumber += span;
            }
        }
    }

    private static int columnSpan(XWPFTableCell cell) {
        var properties = cell.getCTTc().getTcPr();
        if (properties == null || !properties.isSetGridSpan()) {
            return 1;
        }
        BigInteger span = properties.getGridSpan().getVal();
        if (span == null || span.signum() < 1) {
            throw new DocumentExtractionException(MALFORMED, "Word 表格的合并列无法读取。");
        }
        if (span.compareTo(BigInteger.valueOf(MAX_TABLE_COLUMNS)) > 0) {
            throw columnsLimit();
        }
        return span.intValue();
    }

    private static DocumentExtractionException columnsLimit() {
        return new DocumentExtractionException(SIZE_LIMIT, "Word 表格不能超过 20 列。");
    }

    private static final class DocumentBody {
        private final List<SourceFragment> fragments = new ArrayList<>();
        private int elements;
        private int codePoints;

        void addElement() {
            if (++elements > MAX_BODY_ELEMENTS) {
                throw new DocumentExtractionException(SIZE_LIMIT, "Word 文档的段落和表格行合计不能超过 2,000。");
            }
        }

        void append(String location, String text) {
            String visibleText = text.strip();
            codePoints += visibleText.codePointCount(0, visibleText.length());
            if (codePoints > MAX_TEXT_CODE_POINTS) {
                throw new DocumentExtractionException(SIZE_LIMIT, "Word 文档的可提取文字不能超过 50,000 字。");
            }
            if (!visibleText.isEmpty()) {
                fragments.add(new SourceFragment(location, visibleText));
            }
        }
    }
}
