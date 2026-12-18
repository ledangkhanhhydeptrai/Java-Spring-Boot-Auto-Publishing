SocialHub V85 - multi-format Drive still images (cumulative Discovery Media Fix backend)

Input: existing JPEG, PNG, WebP unchanged. New HEIC, HEIF, AVIF, BMP,
classic single-page TIFF, single-frame GIF recognized by MIME and byte signature.
New assets convert to stored JPEG through authenticated Cloudinary upload format=jpg.
Require returned format and HTTPS Cloudinary JPEG URL before saving mapping.
Original Drive file and existing legacy mappings remain unchanged.
New mapping key includes jpg-v1; same workspace/revision remains idempotent.
Known unsupported formats or invalid new image signatures defer that row with
the previous Discovery fix. Provider, access, changed revision, checksum and
other uncertain errors remain fail-closed. No job or database changes.
HEIF primary still image is used; sequences, animated GIF and multipage TIFF
are not supported. JPG conversion does not preserve transparency. Other
direct Cloudinary URLs and manual uploads retain their previous behavior.
No frontend changes in this archive: keep previous Discovery FE patch.
No CI/CD, proxy, quota, application configuration, or migration changes.

From backend root, extract over the current V85 sources.
Recommended: mvn -Dtest=DriveMediaMimeTest,CloudinaryNormalizedImageTest,CompanySheetMediaIsolationTest test
Then: mvn clean verify
Local verification: 41 pure Java smoke assertions PASS, changed service/test Java syntax parsed.
Full Maven build and Mockito/provider tests have NOT been run here (Maven/dependencies
unavailable). HEIC/AVIF signatures are synthetic; actual live conversion through
your Cloudinary account and Threads publication require staging validation.
