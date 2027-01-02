package icu.samoilov.archiver.read

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun zipped(parts: Map<String, String>): ByteArray {
    val data = ByteArrayOutputStream()
    ZipOutputStream(data).use { zip ->
        for ((name, body) in parts) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(body.toByteArray())
            zip.closeEntry()
        }
    }
    return data.toByteArray()
}

internal val attacks = """
    <script>bad()</script><iframe src="https://bad"></iframe><meta http-equiv="refresh" content="0;url=bad">
    <form action="/bad"><input onfocus="bad"></form><svg><script>bad</script></svg>
    <img onerror="bad()" src="&#x68;ttps://bad"><a href="java&#115;cript:bad()">текст</a>
    <img src="//bad"><img src="..%2f..%2f..%2fbad.jpg"><a href="file:///bad">ссылка</a>
    <p style="color:red;background:url(https://bad);background-image:image-set('https://bad' 1x)">пример</p>
    <style>@import "https://bad"; b {font-weight:bold;background:u\72l(//bad)}</style>
"""

internal fun epub(old: Boolean = false, layout: String = "", lock: String? = null) = buildMap {
    put("META-INF/container.xml", """<container><rootfiles><rootfile full-path="Книга/book.opf"/></rootfiles></container>""")
    val nav = if (old) """<item id="toc" href="toc.ncx" media-type="application/x-dtbncx+xml"/>"""
        else """<item id="toc" properties="nav" href="nav.xhtml"/>"""
    put("Книга/book.opf", """
        <package unique-identifier="uid"><metadata>
        <dc:title>Книга</dc:title><dc:creator>Лев</dc:creator><dc:identifier id="uid">123</dc:identifier>
        <meta name="cover" content="picture"/>$layout</metadata><manifest>$nav
        <item id="two" href="2.xhtml"/><item id="one" href="главы/т%20а.xhtml"/>
        <item id="picture" href="рис.png" media-type="image/png"/></manifest>
        <spine toc="toc"><itemref idref="one"/><itemref idref="two"/></spine></package>""")
    if (old) put("Книга/toc.ncx", """
        <ncx><navMap><navPoint><navLabel><text>Первая</text></navLabel><content src="главы/т%20а.xhtml#е"/>
        <navPoint><navLabel><text>Далее</text></navLabel><content src="2.xhtml"/></navPoint></navPoint></navMap></ncx>""")
    else put("Книга/nav.xhtml", """
        <html><nav epub:type="landmarks"><a href="2.xhtml">Не то</a></nav>
        <nav epub:type="toc"><ol><li><a href="главы/т%20а.xhtml#е">Первая</a>
        <ol><li><a href="2.xhtml">Далее</a></li></ol></li></ol></nav></html>""")
    put("Книга/главы/т а.xhtml", """
        <html><head><link rel="stylesheet" href="../css/a.css"/></head>
        <body><p id="е">Зи<b>ма</b> зима</p><img src="../рис.png"><a href="../2.xhtml">дальше</a>$attacks</body></html>""")
    put("Книга/2.xhtml", "<html><body>ЗИМА</body></html>")
    put("Книга/рис.png", "фото")
    put("Книга/a.ttf", "шрифт")
    put("Книга/css/a.css", """@import url(//bad); @font-face {font-family: "Слово";src:url('../a.ttf') format('truetype')}
        p {color:green; background:url(../рис.png); background-image: url(https://bad)}""")
    if (lock != null) put("META-INF/encryption.xml", """<encryption><EncryptedData>
        <EncryptionMethod Algorithm="$lock"/><CipherData><CipherReference URI="Книга/a.ttf"/></CipherData>
        </EncryptedData></encryption>""")
}

internal val fb = """
    <FictionBook><description><title-info><author><first-name>Лев</first-name><last-name>Толстой</last-name></author>
    <book-title>Книга</book-title><coverpage><image xlink:href="#обл"/></coverpage></title-info></description>
    <body><section><title><p>Глава</p></title><p>А & Б<a type="note" l:href="#сн">1</a></p>
    <epigraph><p>Эпиграф</p></epigraph><poem><stanza><v>Строка</v></stanza></poem>
    <section><title>Внутри</title><table><tr><td>Я</td></tr></table></section></section></body>
    <body name="notes"><section id="сн"><title>Сноска</title><p>Текст</p></section></body>
    <binary id="сломано" content-type="image/jpeg">!!!!</binary>
    <binary id="обл" content-type="image/png">0JQ=</binary></FictionBook>
""".trimIndent()

internal val docx = mapOf(
    "word/document.xml" to """
    <w:document><w:body>
    <w:p><w:pPr><w:pStyle w:val="з1"/></w:pPr><w:r><w:t>Заголовок</w:t></w:r></w:p>
    <w:p><w:del><w:r><w:t>удалено</w:t></w:r></w:del><w:ins><w:r><w:rPr><w:b/><w:i/><w:u w:val="single"/><w:strike/></w:rPr>
    <w:t>важно</w:t></w:r></w:ins><w:hyperlink w:anchor="узел"><w:r><w:t>ссылка</w:t></w:r></w:hyperlink>
    <w:r><w:br w:type="page"/><w:footnoteReference w:id="2"/><a:blip r:embed="pic"/></w:r></w:p>
    <w:p><w:pPr><w:numPr><w:numId w:val="3"/></w:numPr></w:pPr><w:r><w:t>Раз</w:t></w:r></w:p>
    <w:p><w:pPr><w:numPr><w:numId w:val="4"/></w:numPr></w:pPr><w:r><w:t>Два</w:t></w:r></w:p>
    <w:tbl><w:tr><w:tc><w:tcPr><w:gridSpan w:val="2"/><w:vMerge w:val="restart"/></w:tcPr>
    <w:p><w:r><w:t>Ячейка</w:t></w:r></w:p></w:tc></w:tr><w:tr><w:tc><w:tcPr><w:vMerge/></w:tcPr></w:tc></w:tr></w:tbl>
    </w:body></w:document>""",
    "word/styles.xml" to """<w:styles><w:style w:styleId="з1"><w:pPr><w:outlineLvl w:val="1"/></w:pPr></w:style></w:styles>""",
    "word/_rels/document.xml.rels" to """<Relationships><Relationship Id="pic" Target="media/рис.png"/></Relationships>""",
    "word/media/рис.png" to "фото",
    "word/numbering.xml" to """<numbering><abstractNum abstractNumId="1"><lvl ilvl="0"><numFmt val="bullet"/></lvl>
       </abstractNum><num numId="3"><abstractNumId val="1"/></num></numbering>""",
    "word/footnotes.xml" to """<footnotes><footnote id="2"><p><r><t>Примечание</t></r></p></footnote></footnotes>"""
)

internal val odt = mapOf("content.xml" to """
    <office:document-content><style:style style:name="Ж"><style:text-properties fo:font-weight="bold"/></style:style>
    <office:body><office:text><text:h text:outline-level="2">Заголовок</text:h>
    <text:p><text:span text:style-name="Ж">важно</text:span><text:soft-page-break/>
    <text:a xlink:href="#узел">ссылка</text:a><draw:frame><draw:image xlink:href="Pictures/рис.png"/></draw:frame>
    <text:note><text:note-citation>2</text:note-citation><text:note-body>Примечание</text:note-body></text:note></text:p>
    <text:list><text:list-item>Раз</text:list-item></text:list>
    <table:table><table:table-row><table:table-cell table:number-columns-spanned="2" table:number-rows-spanned="2">
    <text:p>Ячейка</text:p></table:table-cell></table:table-row></table:table>
    </office:text></office:body></office:document-content>""", "Pictures/рис.png" to "фото")

internal val xlsx = mapOf("xl/workbook.xml" to """
    <workbook><sheets><sheet name="Лист" r:id="r1"/><sheet name="Итог" r:id="r2"/></sheets></workbook>""",
    "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="r1" Target="worksheets/а.xml"/>
        <Relationship Id="r2" Target="/xl/worksheets/б.xml"/></Relationships>""",
    "xl/sharedStrings.xml" to "<sst><si><r><t>Сло</t></r><r><t>во</t></r></si></sst>",
    "xl/styles.xml" to """<styleSheet><numFmts><numFmt numFmtId="164" formatCode="dd.mm.yyyy"/></numFmts>
        <cellXfs><xf numFmtId="0"/><xf numFmtId="164"/><xf numFmtId="14"/></cellXfs></styleSheet>""",
    "xl/worksheets/а.xml" to """<worksheet><sheetData><row r="1"><c t="s"><v>0</v></c>
        <c r="C1" t="inlineStr"><is><t>Тут</t></is></c><c s="1"><v>45292</v></c><c t="b"><v>1</v></c>
        <c t="e"><v>#REF!</v></c><c><f>2+3</f><v>5</v></c></row></sheetData></worksheet>""",
    "xl/worksheets/б.xml" to """<worksheet><row r="3"><c s="2"><v>45292</v></c></row></worksheet>""")

internal val ods = mapOf("content.xml" to """
    <office:document><table:table table:name="Лист"><table:table-row table:number-rows-repeated="2">
    <table:table-cell><text:p>Слово</text:p></table:table-cell><table:table-cell/>
    <table:table-cell office:string-value="Тут" office:value-type="string"/>
    <table:table-cell office:date-value="2024-01-01" office:value-type="date"/>
    <table:table-cell office:boolean-value="true" office:value-type="boolean"/>
    <table:table-cell office:value-type="error"><text:p>#REF!</text:p></table:table-cell>
    <table:table-cell table:formula="of:=2+3" office:value="5"/></table:table-row></table:table>
    <table:table table:name="Итог"><table:table-row><table:table-cell table:number-columns-repeated="2" office:value="1"/>
    </table:table-row></table:table></office:document>""")
