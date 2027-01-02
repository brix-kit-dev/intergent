import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.openxml4j.opc.PackageRelationship;
import org.apache.poi.openxml4j.opc.PackageRelationshipTypes;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.utils.XMLReaderUtils;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;

/**
 * Writes slides one after the other, each below its title, or below its number when it has none, so that nothing seems to belong
 * to the slide before. The library says neither which box is the title nor which ones only show the slide's number, the date or
 * the foot of each slide, so the slides are looked through for those first.
 */
final class Slides extends Tables {

    private static final String NOTES = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide";
    private static final String OFFICE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

    private final List<Slide> slides;
    private final int most;
    private int number;
    private Slide slide;

    /** @param most how many slides there may be */
    Slides(ContentHandler page, OPCPackage deck, int most) throws Exception {
        super(page);
        this.most = most;
        this.slides = slides(deck);
    }

    /** @param left what is not written again, without its spaces, as the library may put others */
    private record Slide(String title, Set<String> left) {
    }

    private static List<Slide> slides(OPCPackage deck) throws Exception {
        List<Slide> slides = new ArrayList<>();
        PackagePart list = deck.getPartsByRelationshipType(PackageRelationshipTypes.CORE_DOCUMENT).getFirst();
        for (Element each : elements(read(list), "sldId")) {
            PackageRelationship where = list.getRelationship(each.getAttributeNS(OFFICE, "id"));
            if (where == null) {
                continue; // It is listed once more, in a section.
            }
            PackagePart slide = list.getRelatedPart(where);
            List<String> title = new ArrayList<>();
            Set<String> left = new HashSet<>();
            look(slide, title, left);
            for (PackageRelationship notes : slide.getRelationshipsByType(NOTES)) {
                look(slide.getRelatedPart(notes), new ArrayList<>(), left);
            }
            slides.add(new Slide(String.join(" ", title), left));
        }
        return slides;
    }

    private static void look(PackagePart slide, List<String> title, Set<String> left) throws Exception {
        Element all = read(slide);
        for (Element field : elements(all, "fld")) {
            if (field.getAttribute("type").equals("slidenum")) {
                left.add(words(field).replaceAll("\\s+", ""));
            }
        }
        for (Element box : elements(all, "sp")) {
            for (Element place : elements(box, "ph")) {
                String type = place.getAttribute("type");
                boolean isTitle = type.equals("title") || type.equals("ctrTitle");
                if (isTitle || Set.of("sldNum", "dt", "ftr", "hdr").contains(type)) {
                    for (Element paragraph : elements(box, "p")) {
                        String words = words(paragraph);
                        left.add(words.replaceAll("\\s+", ""));
                        if (isTitle && !words.isBlank()) {
                            title.add(words.strip());
                        }
                    }
                }
            }
        }
    }

    private static Element read(PackagePart part) throws Exception {
        try (InputStream in = part.getInputStream()) {
            return XMLReaderUtils.buildDOM(in, new ParseContext()).getDocumentElement();
        }
    }

    private static String words(Element within) {
        StringBuilder words = new StringBuilder();
        for (Element each : elements(within, "*")) {
            words.append(each.getLocalName().equals("t") ? each.getTextContent() : each.getLocalName().equals("br") ? " " : "");
        }
        return words.toString();
    }

    private static List<Element> elements(Element within, String name) {
        NodeList found = within.getElementsByTagNameNS("*", name);
        List<Element> elements = new ArrayList<>();
        for (int i = 0; i < found.getLength(); i++) {
            elements.add((Element) found.item(i));
        }
        return elements;
    }

    @Override
    public void startElement(String uri, String name, String qName, Attributes attributes) throws SAXException {
        if (name.equals("div") && "slide-content".equals(attributes.getValue("class"))) {
            if (++number > most) {
                throw new Reader.TooManyPages();
            }
            slide = number <= slides.size() ? slides.get(number - 1) : new Slide("", Set.of());
            heading(slide.title().isEmpty() ? Integer.toString(number) : slide.title());
        }
        super.startElement(uri, name, qName, attributes);
    }

    @Override
    void paragraph(String text) throws SAXException {
        if (slide == null || !slide.left().contains(text.replaceAll("\\s+", ""))) {
            super.paragraph(text);
        }
    }
}
