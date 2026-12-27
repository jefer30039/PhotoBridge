@preconcurrency import AVFoundation
import Photos

/// La cámara lenta del iPhone es un video normal con muchos fotogramas y, aparte, qué tramo se ve
/// lento. Android no lee eso: guarda el video entero lento con una etiqueta, y Google Fotos deja elegir
/// ahí el tramo. El del iPhone no se puede indicar. La imagen no se recomprime; el sonido sí, porque
/// hay que alargarlo.
enum SlowMotion {
    /// Un tramo del video y cuándo se ve.
    struct Piece: Equatable, Sendable {
        let source: CMTimeRange
        let target: CMTimeRange
    }

    struct Timeline: Sendable {
        let pieces: [Piece]
        /// Los tramos son de la versión editada, no del original.
        let usesRender: Bool
    }

    /// `nil` si no hay nada lento: por ejemplo, si se quitó el efecto.
    static func timeline(of asset: PHAsset) async throws -> Timeline? {
        let options = PHVideoRequestOptions()
        options.version = .current
        options.deliveryMode = .highQualityFormat
        options.isNetworkAccessAllowed = true
        let composition: AVComposition? = try await withCheckedThrowingContinuation { continuation in
            PHImageManager.default().requestAVAsset(forVideo: asset, options: options) { @Sendable video, _, info in
                if let video {
                    continuation.resume(returning: video as? AVComposition)
                } else {
                    continuation.resume(throwing: (info?[PHImageErrorKey] as? any Error) ?? CocoaError(.fileReadUnknown))
                }
            }
        }
        guard let composition else { return nil }
        return try await timeline(of: composition)
    }

    static func timeline(of composition: AVComposition) async throws -> Timeline? {
        guard let track = try await composition.loadTracks(withMediaType: .video).first else { return nil }
        let segments = try await track.load(.segments).compactMap { $0 as? AVCompositionTrackSegment }.filter { !$0.isEmpty }
        let pieces = segments.map { Piece(source: $0.timeMapping.source, target: $0.timeMapping.target) }
        guard pieces.contains(where: { $0.target.duration.seconds > $0.source.duration.seconds * 1.01 }) else { return nil }
        return Timeline(
            pieces: pieces,
            usesRender: segments.contains { $0.sourceURL?.lastPathComponent.contains("FullSizeRender") == true })
    }

    /// Cuándo se ve un instante del original. Fuera de los tramos sigue al ritmo del más cercano.
    static func shown(_ time: CMTime, in pieces: [Piece]) -> CMTime {
        guard time.isNumeric, let last = pieces.last else { return time }
        let piece = pieces.first { time < $0.source.end } ?? last
        let rate = piece.target.duration.seconds / piece.source.duration.seconds
        return CMTime(
            seconds: piece.target.start.seconds + (time - piece.source.start).seconds * rate, preferredTimescale: timescale)
    }

    /// Los fotogramas por segundo a los que se grabó, de los que Google Fotos trata como cámara lenta.
    static func captureRate(_ measured: Float) -> Double? {
        [120, 240, 480, 960].first { abs(Double(measured) / $0 - 1) < 0.1 }
    }

    /// Todo a la misma velocidad, sin salirse de lo que se ve en el iPhone si está recortado.
    static func whole(_ pieces: [Piece], slower factor: Double) -> Piece {
        let source = CMTimeRange(start: pieces.first?.source.start ?? .zero, end: pieces.last?.source.end ?? .zero)
        let duration = CMTime(seconds: source.duration.seconds * factor, preferredTimescale: timescale)
        return Piece(source: source, target: CMTimeRange(start: .zero, duration: duration))
    }

    private static func captureTag(_ rate: Double) -> AVMetadataItem {
        let item = AVMutableMetadataItem()
        item.identifier = AVMetadataIdentifier(rawValue: "mdta/com.android.capture.fps")
        item.dataType = kCMMetadataBaseDataType_Float32 as String
        item.value = Float(rate) as NSNumber
        return item
    }

    @concurrent
    static func write(_ source: URL, pieces: [Piece], to output: URL) async throws {
        let asset = AVURLAsset(url: source)
        guard let track = try await asset.loadTracks(withMediaType: .video).first else { throw CocoaError(.fileReadCorruptFile) }
        let rate = captureRate(try await track.load(.nominalFrameRate))
        // Si no es una velocidad que Google Fotos reconozca, al menos se ve como en el iPhone.
        let pieces = rate.map { [whole(pieces, slower: $0 / 30)] } ?? pieces
        guard let start = pieces.first?.target.start, let last = pieces.last else { throw CocoaError(.fileReadCorruptFile) }

        let writer = try AVAssetWriter(outputURL: output, fileType: .mov)
        // Fecha, lugar y cámara. Menos lo que le diría a un iPhone que lo ponga lento otra vez.
        writer.metadata = try await asset.load(.metadata).filter {
            $0.identifier?.rawValue.contains("playback-intent") != true
        } + (rate.map { [captureTag($0)] } ?? [])

        let reader = try AVAssetReader(asset: asset)
        let frames = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
        reader.add(frames)
        // Sin descomprimir, llegan con el tiempo interno del archivo, que no siempre empieza en cero.
        let edit = try await track.load(.segments).first { !$0.isEmpty }?.timeMapping
        let offset = edit.map { $0.target.start - $0.source.start } ?? .zero
        let video = AVAssetWriterInput(
            mediaType: .video, outputSettings: nil, sourceFormatHint: try await track.load(.formatDescriptions).first)
        video.transform = try await track.load(.preferredTransform)
        video.mediaTimeScale = timescale
        writer.add(video)

        var readers = [reader]
        var lanes = [Lane(input: video, next: {
            while let sample = frames.copyNextSampleBuffer() {
                if sample.numSamples > 0 { return try retimed(sample, by: offset, pieces) }
            }
            return nil
        })]
        if let (reader, lane) = try await audio(of: asset, pieces: pieces) {
            writer.add(lane.input)
            readers.append(reader)
            lanes.append(lane)
        }

        for reader in readers where !reader.startReading() { throw reader.error ?? CocoaError(.fileReadUnknown) }
        guard writer.startWriting() else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
        writer.startSession(atSourceTime: start)
        do {
            while !lanes.isEmpty {
                try Task.checkCancellation()
                guard writer.status == .writing else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
                // El que escribe espera a que avancen los dos: se le da al que pueda recibir.
                guard let index = lanes.firstIndex(where: \.input.isReadyForMoreMediaData) else {
                    try await Task.sleep(for: .milliseconds(5))
                    continue
                }
                if let sample = try lanes[index].next() {
                    guard lanes[index].input.append(sample) else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
                } else {
                    lanes.remove(at: index).input.markAsFinished()
                }
            }
            for reader in readers where reader.status != .completed { throw reader.error ?? CocoaError(.fileReadUnknown) }
        } catch {
            readers.forEach { $0.cancelReading() }
            writer.cancelWriting()
            throw error
        }
        writer.endSession(atSourceTime: last.target.end)
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
    }

    private struct Lane {
        let input: AVAssetWriterInput
        let next: () throws -> CMSampleBuffer?
    }

    private static let timescale: CMTimeScale = 24_000

    private static func retimed(_ sample: CMSampleBuffer, by offset: CMTime, _ pieces: [Piece]) throws -> CMSampleBuffer {
        let timing = try sample.sampleTimingInfos().map { info in
            let time = info.presentationTimeStamp + offset
            let start = shown(time, in: pieces)
            let end = info.duration.isNumeric ? shown(time + info.duration, in: pieces) : nil
            return CMSampleTimingInfo(
                duration: end.map { $0 - start } ?? .invalid,
                presentationTimeStamp: start,
                decodeTimeStamp: shown(info.decodeTimeStamp + offset, in: pieces))
        }
        return try CMSampleBuffer(copying: sample, withNewTiming: timing)
    }

    /// Más grave en el tramo lento, como en el iPhone.
    private static func audio(of asset: AVURLAsset, pieces: [Piece]) async throws -> (AVAssetReader, Lane)? {
        guard let track = try await asset.loadTracks(withMediaType: .audio).first else { return nil }
        let available = try await track.load(.timeRange)
        let stretched = AVMutableComposition()
        guard let copy = stretched.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid)
        else { return nil }
        for piece in pieces {
            let range = piece.source.intersection(available)
            guard range.duration > .zero else { continue }
            let start = shown(range.start, in: pieces)
            try copy.insertTimeRange(range, of: track, at: start)
            copy.scaleTimeRange(CMTimeRange(start: start, duration: range.duration), toDuration: shown(range.end, in: [piece]) - start)
        }
        let format = try await track.load(.formatDescriptions).first?.audioStreamBasicDescription
        let channels = min(2, max(1, Int(format?.mChannelsPerFrame ?? 1)))
        let reader = try AVAssetReader(asset: stretched)
        let output = AVAssetReaderAudioMixOutput(audioTracks: [copy], audioSettings: [
            AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 44_100, AVNumberOfChannelsKey: channels,
            AVLinearPCMBitDepthKey: 16, AVLinearPCMIsFloatKey: false,
            AVLinearPCMIsBigEndianKey: false, AVLinearPCMIsNonInterleaved: false,
        ])
        output.audioTimePitchAlgorithm = .varispeed
        reader.add(output)
        let input = AVAssetWriterInput(mediaType: .audio, outputSettings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 44_100, AVNumberOfChannelsKey: channels,
            AVEncoderBitRateKey: 96_000 * channels,
        ])
        return (reader, Lane(input: input, next: { output.copyNextSampleBuffer() }))
    }
}
