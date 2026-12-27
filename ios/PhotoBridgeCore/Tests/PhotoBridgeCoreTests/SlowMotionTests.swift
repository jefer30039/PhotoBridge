import AVFoundation
import Testing
@testable import PhotoBridgeCore

/// Con un video de 1 s a 240 fps que en el iPhone se ve lento, 8 veces, entre 0,25 y 0,75 s.
struct SlowMotionTests {
    let source = Bundle.module.url(forResource: "240fps", withExtension: "mov")!

    /// Como lo entrega PhotoKit.
    func composition(slow: Bool = true) async throws -> AVComposition {
        let composition = AVMutableComposition()
        let asset = AVURLAsset(url: source)
        let track = try #require(try await asset.loadTracks(withMediaType: .video).first)
        let copy = try #require(composition.addMutableTrack(withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid))
        try copy.insertTimeRange(range(0, 1), of: track, at: .zero)
        if slow { copy.scaleTimeRange(range(0.25, 0.75), toDuration: time(4)) }
        return composition
    }

    func time(_ seconds: Double) -> CMTime { CMTime(seconds: seconds, preferredTimescale: 24_000) }
    func range(_ start: Double, _ end: Double) -> CMTimeRange { CMTimeRange(start: time(start), end: time(end)) }

    @Test func readsTheSlowPart() async throws {
        let timeline = try #require(try await SlowMotion.timeline(of: composition()))
        #expect(!timeline.usesRender)
        #expect(timeline.pieces.count == 3)
        for (original, seen) in [(0.1, 0.1), (0.5, 2.25), (0.75, 4.25), (0.9, 4.4), (1.1, 4.6)] {
            #expect(abs(SlowMotion.shown(time(original), in: timeline.pieces).seconds - seen) < 0.01)
        }
        #expect(try await SlowMotion.timeline(of: composition(slow: false)) == nil)
    }

    @Test func keepsToWhatIsSeenWhenTrimmed() {
        let whole = SlowMotion.whole(
            [.init(source: range(0.2, 0.5), target: range(0, 0.3)), .init(source: range(0.5, 0.7), target: range(0.3, 1.9))], slower: 8)
        #expect(whole.source == range(0.2, 0.7))
        #expect(whole.target == range(0, 4))
    }

    @Test func recognizesTheCaptureRate() {
        #expect(SlowMotion.captureRate(239.76) == 240)
        #expect(SlowMotion.captureRate(119.9) == 120)
        #expect(SlowMotion.captureRate(60) == nil)
    }

    @Test func writesItAllSlowWithoutLosingFrames() async throws {
        let timeline = try #require(try await SlowMotion.timeline(of: composition()))
        let tagged = try await taggedSource()
        let output = URL.temporaryDirectory.appending(path: UUID().uuidString + ".mov")
        defer { [tagged, output].forEach { try? FileManager.default.removeItem(at: $0) } }
        try await SlowMotion.write(tagged, pieces: timeline.pieces, to: output)

        let result = AVURLAsset(url: output)
        let video = try #require(try await result.loadTracks(withMediaType: .video).first)
        let audio = try #require(try await result.loadTracks(withMediaType: .audio).first)
        #expect(abs(try await video.load(.timeRange).duration.seconds - 8) < 0.05)
        #expect(abs(try await audio.load(.timeRange).duration.seconds - 8) < 0.1)

        let original = try await frames(of: AVURLAsset(url: source)), written = try await frames(of: result)
        #expect(original.count == 240)
        #expect(written.count == 240)
        for index in original.indices {
            #expect(abs(written[index].seconds - original[index].seconds * 8) < 0.001)
        }

        #expect(try await identifiers(of: AVURLAsset(url: tagged)).isSuperset(of: [location, intent]))
        let metadata = try await identifiers(of: result)
        #expect(metadata.contains(location))
        #expect(!metadata.contains(intent))
        // Con esto Google Fotos deja elegir el tramo lento.
        let tag = try #require(try await result.load(.metadata).first { $0.identifier?.rawValue == "mdta/com.android.capture.fps" })
        #expect(tag.dataType == kCMMetadataBaseDataType_Float32 as String)
        #expect(try await tag.load(.numberValue)?.floatValue == 240)
    }

    private let location = AVMetadataIdentifier.quickTimeMetadataLocationISO6709
    private let intent = AVMetadataIdentifier(rawValue: "mdta/com.apple.quicktime.full-frame-rate-playback-intent")

    /// El mismo video con los datos que pone el iPhone.
    private func taggedSource() async throws -> URL {
        let url = URL.temporaryDirectory.appending(path: UUID().uuidString + ".mov")
        let session = try #require(AVAssetExportSession(asset: AVURLAsset(url: source), presetName: AVAssetExportPresetPassthrough))
        session.metadata = [(location, "+40.4168-003.7038/"), (intent, "1")].map { identifier, value in
            let item = AVMutableMetadataItem()
            item.identifier = identifier
            item.dataType = kCMMetadataBaseDataType_UTF8 as String
            item.value = value as NSString
            return item
        }
        try await session.export(to: url, as: .mov)
        return url
    }

    private func identifiers(of asset: AVURLAsset) async throws -> Set<AVMetadataIdentifier> {
        Set(try await asset.load(.metadata).compactMap(\.identifier))
    }

    private func frames(of asset: AVURLAsset) async throws -> [CMTime] {
        let track = try #require(try await asset.loadTracks(withMediaType: .video).first)
        let reader = try AVAssetReader(asset: asset)
        // Descomprimidos: así también se comprueba que se puede ver.
        let output = AVAssetReaderTrackOutput(
            track: track, outputSettings: [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA])
        reader.add(output)
        reader.startReading()
        var times: [CMTime] = []
        while let sample = output.copyNextSampleBuffer() {
            if sample.numSamples > 0 { times.append(sample.presentationTimeStamp) }
        }
        #expect(reader.status == .completed)
        return times
    }
}
