package io.github.jefer30039.photobridge.motionphoto

/** Los metadatos que dicen «esto es una Motion Photo y el video está al final». */
internal fun motionPhotoXmp(
    existing: String?, imageMime: String, videoMime: String, videoLength: Int, padding: Int, timestampUs: Long,
): ByteArray {
    if (existing != null && "MotionPhoto=" in existing) unsupported("ya es una Motion Photo")
    val description = """
        <rdf:Description rdf:about=""
            xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
            xmlns:Container="http://ns.google.com/photos/1.0/container/"
            xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
            GCamera:MotionPhoto="1"
            GCamera:MotionPhotoVersion="1"
            GCamera:MotionPhotoPresentationTimestampUs="$timestampUs">
          <Container:Directory>
            <rdf:Seq>
              <rdf:li rdf:parseType="Resource">
                <Container:Item Item:Mime="$imageMime" Item:Semantic="Primary" Item:Length="0" Item:Padding="$padding"/>
              </rdf:li>
              <rdf:li rdf:parseType="Resource">
                <Container:Item Item:Mime="$videoMime" Item:Semantic="MotionPhoto" Item:Length="$videoLength" Item:Padding="0"/>
              </rdf:li>
            </rdf:Seq>
          </Container:Directory>
        </rdf:Description>
    """.trimIndent()
    // Lo que ya traía la foto (recorte de retrato, valoración…) se conserva.
    val close = existing?.lastIndexOf("</rdf:RDF>") ?: -1
    val packet = if (existing != null && close >= 0) {
        existing.substring(0, close) + description + "\n" + existing.substring(close)
    } else {
        "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n" +
            "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n" +
            description + "\n</rdf:RDF>\n</x:xmpmeta>"
    }
    return packet.toByteArray()
}
