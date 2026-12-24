package ru.injent.service.workbook

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.namespace.QName
import javax.xml.stream.XMLEventFactory
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLOutputFactory
import javax.xml.stream.events.StartElement

private val spreadsheetNamespaces = setOf(
    "http://schemas.openxmlformats.org/spreadsheetml/2006/main",
    "http://purl.oclc.org/ooxml/spreadsheetml/main",
)
private val rgbAttribute = QName("rgb")
private val rgbHex = Regex("[0-9A-Fa-f]{6}")
private val argbHex = Regex("[0-9A-Fa-f]{8}")

internal fun copyWithNormalizedXlsxColors(source: Path, target: Path) {
    val inputFactory = XMLInputFactory.newFactory().apply {
        setProperty(XMLInputFactory.SUPPORT_DTD, false)
        setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
    }
    ZipFile(source.toFile()).use { archive ->
        val changed = archive.entries().asSequence().filter { entry ->
            entry.name.startsWith("xl/") && entry.name.endsWith(".xml") &&
                archive.getInputStream(entry).use { input ->
                    val reader = inputFactory.createXMLEventReader(input)
                    try {
                        generateSequence { if (reader.hasNext()) reader.nextEvent() else null }
                            .any { event -> event.isStartElement && event.asStartElement().needsArgbNormalization() }
                    } finally {
                        reader.close()
                    }
                }
        }.mapTo(mutableSetOf(), ZipEntry::getName)

        if (changed.isEmpty()) {
            Files.copy(source, target, REPLACE_EXISTING)
            return
        }

        val outputFactory = XMLOutputFactory.newFactory()
        val events = XMLEventFactory.newFactory()
        ZipOutputStream(Files.newOutputStream(target).buffered()).use { output ->
            for (entry in archive.entries()) {
                output.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                archive.getInputStream(entry).use { input ->
                    if (entry.name in changed) {
                        val reader = inputFactory.createXMLEventReader(input)
                        val writer = outputFactory.createXMLEventWriter(output, "UTF-8")
                        try {
                            while (reader.hasNext()) {
                                val event = reader.nextEvent()
                                writer.add(when {
                                    event.isStartDocument -> events.createStartDocument("UTF-8")
                                    event.isStartElement && event.asStartElement().needsArgbNormalization() ->
                                        event.asStartElement().withArgb(events)
                                    else -> event
                                })
                            }
                            writer.flush()
                        } finally {
                            reader.close()
                        }
                    } else {
                        input.copyTo(output)
                    }
                }
                output.closeEntry()
            }
        }
    }
}

private fun StartElement.needsArgbNormalization(): Boolean =
    name.namespaceURI in spreadsheetNamespaces &&
        getAttributeByName(rgbAttribute)?.value?.let { !argbHex.matches(it) } == true

private fun StartElement.withArgb(events: XMLEventFactory): StartElement {
    val rgb = getAttributeByName(rgbAttribute).value
    val updated = attributes.asSequence().filter { it.name != rgbAttribute }.toMutableList()
    when {
        rgbHex.matches(rgb) -> updated += events.createAttribute(rgbAttribute, "FF${rgb.uppercase()}")
        // Palette entries need an explicit color so subsequent indices continue to refer to the same entries.
        name.localPart == "rgbColor" -> updated += events.createAttribute(rgbAttribute, "FF000000")
    }
    return events.createStartElement(name, updated.iterator(), namespaces)
}
