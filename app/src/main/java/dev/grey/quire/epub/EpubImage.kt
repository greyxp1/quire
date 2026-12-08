package dev.grey.quire.epub

import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import okio.Buffer
import java.util.zip.ZipFile

/** An image inside an open EPUB, read straight from the zip on demand. */
data class EpubImage(val zip: ZipFile, val path: String)

class EpubImageFetcher(private val data: EpubImage, private val options: Options) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val buffer = data.zip.entryStream(data.path)?.use { Buffer().readFrom(it) } ?: error("Missing image ${data.path}")
        return SourceFetchResult(ImageSource(buffer, options.fileSystem), null, DataSource.DISK)
    }

    class Factory : Fetcher.Factory<EpubImage> {
        override fun create(data: EpubImage, options: Options, imageLoader: ImageLoader) = EpubImageFetcher(data, options)
    }
}

class EpubImageKeyer : Keyer<EpubImage> {
    override fun key(data: EpubImage, options: Options) = "${data.zip.name}!${data.path}"
}
