// JNI bindings between com.sejin.pdfviewer.pdf.PdfiumNative and PDFium.
//
// PDFium is not thread safe, so the Kotlin side calls everything here from a single thread.
// Coordinates passed in and out are PDF page space (points, origin bottom-left) unless noted.

#include <jni.h>

#include <errno.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <limits>
#include <vector>

#include "fpdf_annot.h"
#include "fpdf_edit.h"
#include "fpdf_flatten.h"
#include "fpdf_ppo.h"
#include "fpdf_save.h"
#include "fpdf_text.h"
#include "fpdfview.h"

namespace {

int g_open_error = FPDF_ERR_SUCCESS;

struct Document {
  FPDF_DOCUMENT doc = nullptr;
  FPDF_FILEACCESS access{};
  int fd = -1;
};

struct FdWriter {
  FPDF_FILEWRITE base;  // Must stay first: PDFium hands back a pointer to it.
  int fd;
  bool ok;
};

int ReadBlock(void* param, unsigned long position, unsigned char* buffer, unsigned long size) {
  int fd = static_cast<Document*>(param)->fd;
  unsigned long done = 0;
  while (done < size) {
    ssize_t n = pread(fd, buffer + done, size - done, static_cast<off_t>(position + done));
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return 0;
    done += static_cast<unsigned long>(n);
  }
  return 1;
}

int WriteBlock(FPDF_FILEWRITE* self, const void* data, unsigned long size) {
  auto* writer = reinterpret_cast<FdWriter*>(self);
  const auto* bytes = static_cast<const unsigned char*>(data);
  unsigned long done = 0;
  while (done < size) {
    ssize_t n = write(writer->fd, bytes + done, size - done);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) {
      writer->ok = false;
      return 0;
    }
    done += static_cast<unsigned long>(n);
  }
  return 1;
}

FPDF_DOCUMENT Doc(jlong handle) { return reinterpret_cast<Document*>(handle)->doc; }

FPDF_PAGE Page(jlong handle) { return reinterpret_cast<FPDF_PAGE>(handle); }

FPDF_TEXTPAGE TextPage(jlong handle) { return reinterpret_cast<FPDF_TEXTPAGE>(handle); }

// Kotlin strings are UTF-16, which is what PDFium's FPDF_WIDESTRING expects.
std::vector<FPDF_WCHAR> ToWide(JNIEnv* env, jstring text) {
  std::vector<FPDF_WCHAR> wide;
  if (text) {
    jsize length = env->GetStringLength(text);
    wide.resize(static_cast<size_t>(length));
    env->GetStringRegion(text, 0, length, reinterpret_cast<jchar*>(wide.data()));
  }
  wide.push_back(0);
  return wide;
}

void SetArgbColor(FPDF_ANNOTATION annot, FPDFANNOT_COLORTYPE type, jint argb) {
  auto color = static_cast<uint32_t>(argb);
  FPDFAnnot_SetColor(annot, type, (color >> 16) & 0xFF, (color >> 8) & 0xFF, color & 0xFF, (color >> 24) & 0xFF);
}

void SetRect(FPDF_ANNOTATION annot, float left, float bottom, float right, float top) {
  FS_RECTF rect{std::min(left, right), std::max(top, bottom), std::max(left, right), std::min(top, bottom)};
  FPDFAnnot_SetRect(annot, &rect);
}

// Finishes a newly created annotation and returns its index on the page.
jint Finish(FPDF_PAGE page, FPDF_ANNOTATION annot, int flags) {
  FPDFAnnot_SetFlags(annot, flags);
  int index = FPDFPage_GetAnnotIndex(page, annot);
  FPDFPage_CloseAnnot(annot);
  return index;
}

jfloatArray ToJava(JNIEnv* env, const std::vector<float>& values) {
  jfloatArray array = env->NewFloatArray(static_cast<jsize>(values.size()));
  if (array && !values.empty()) {
    env->SetFloatArrayRegion(array, 0, static_cast<jsize>(values.size()), values.data());
  }
  return array;
}

}  // namespace

#define JNI_FN(name) Java_com_sejin_pdfviewer_pdf_PdfiumNative_##name

extern "C" {

JNIEXPORT void JNICALL JNI_FN(initLibrary)(JNIEnv*, jclass) {
  static bool initialized = false;
  if (initialized) return;
  FPDF_LIBRARY_CONFIG config{};
  config.version = 2;
  FPDF_InitLibraryWithConfig(&config);
  initialized = true;
}

// Returns a document handle, or 0 on failure with the reason in getOpenError(). Reads lazily
// from |fd|, which must stay open and unchanged until the document is closed.
//
// Handles are pointers, and on arm64 Android heap pointers carry a tag in the top byte, so a
// valid handle is often negative as a jlong: only 0 means failure.
JNIEXPORT jlong JNICALL JNI_FN(openDocument)(JNIEnv* env, jclass, jint fd, jstring password) {
  struct stat info{};
  if (fstat(fd, &info) != 0 || info.st_size <= 0) {
    g_open_error = FPDF_ERR_FILE;
    return 0;
  }
  auto* document = new Document();
  document->fd = fd;
  document->access.m_FileLen = static_cast<unsigned long>(info.st_size);
  document->access.m_GetBlock = ReadBlock;
  document->access.m_Param = document;
  const char* utf8 = password ? env->GetStringUTFChars(password, nullptr) : nullptr;
  document->doc = FPDF_LoadCustomDocument(&document->access, utf8);
  if (utf8) env->ReleaseStringUTFChars(password, utf8);
  if (!document->doc) {
    unsigned long error = FPDF_GetLastError();
    delete document;
    g_open_error = static_cast<int>(error == FPDF_ERR_SUCCESS ? FPDF_ERR_UNKNOWN : error);
    return 0;
  }
  g_open_error = FPDF_ERR_SUCCESS;
  return reinterpret_cast<jlong>(document);
}

// The FPDF_ERR_* code for the last failed openDocument().
JNIEXPORT jint JNICALL JNI_FN(getOpenError)(JNIEnv*, jclass) { return g_open_error; }

JNIEXPORT void JNICALL JNI_FN(closeDocument)(JNIEnv*, jclass, jlong doc) {
  auto* document = reinterpret_cast<Document*>(doc);
  FPDF_CloseDocument(document->doc);
  delete document;
}

JNIEXPORT jint JNICALL JNI_FN(getPageCount)(JNIEnv*, jclass, jlong doc) { return FPDF_GetPageCount(Doc(doc)); }

// Fills |out| with width, height pairs in points, as displayed (after the page's /Rotate).
JNIEXPORT void JNICALL JNI_FN(getPageSizes)(JNIEnv* env, jclass, jlong doc, jfloatArray out) {
  int count = FPDF_GetPageCount(Doc(doc));
  std::vector<float> sizes(static_cast<size_t>(count) * 2);
  for (int i = 0; i < count; ++i) {
    FS_SIZEF size{};
    if (!FPDF_GetPageSizeByIndexF(Doc(doc), i, &size) || size.width <= 0 || size.height <= 0) {
      size.width = 612;
      size.height = 792;
    }
    sizes[2 * i] = size.width;
    sizes[2 * i + 1] = size.height;
  }
  env->SetFloatArrayRegion(out, 0, static_cast<jsize>(sizes.size()), sizes.data());
}

JNIEXPORT jlong JNICALL JNI_FN(loadPage)(JNIEnv*, jclass, jlong doc, jint index) {
  return reinterpret_cast<jlong>(FPDF_LoadPage(Doc(doc), index));
}

JNIEXPORT void JNICALL JNI_FN(closePage)(JNIEnv*, jclass, jlong page) { FPDF_ClosePage(Page(page)); }

// Writes into |out| the affine map [a b c d e f] from page space to display space: points with
// the origin at the top-left of the page as shown, after /Rotate and the crop box offset.
JNIEXPORT void JNICALL JNI_FN(getPageMatrix)(JNIEnv* env, jclass, jlong page, jfloatArray out) {
  FPDF_PAGE p = Page(page);
  // FPDF_PageToDevice only reports whole device pixels, so sample on a finely scaled device.
  const double scale = 64.0;
  const double step = 1000.0;
  int width = std::max(1, static_cast<int>(std::lround(FPDF_GetPageWidthF(p) * scale)));
  int height = std::max(1, static_cast<int>(std::lround(FPDF_GetPageHeightF(p) * scale)));
  int x0 = 0, y0 = 0, x1 = 0, y1 = 0, x2 = 0, y2 = 0;
  FPDF_PageToDevice(p, 0, 0, width, height, 0, 0.0, 0.0, &x0, &y0);
  FPDF_PageToDevice(p, 0, 0, width, height, 0, step, 0.0, &x1, &y1);
  FPDF_PageToDevice(p, 0, 0, width, height, 0, 0.0, step, &x2, &y2);
  float matrix[6] = {
      static_cast<float>((x1 - x0) / (step * scale)), static_cast<float>((y1 - y0) / (step * scale)),
      static_cast<float>((x2 - x0) / (step * scale)), static_cast<float>((y2 - y0) / (step * scale)),
      static_cast<float>(x0 / scale),                 static_cast<float>(y0 / scale),
  };
  env->SetFloatArrayRegion(out, 0, 6, matrix);
}

// Zeroes the first |size| bytes of a direct buffer.
JNIEXPORT void JNICALL JNI_FN(clearBuffer)(JNIEnv* env, jclass, jobject buffer, jint size) {
  void* pixels = env->GetDirectBufferAddress(buffer);
  if (pixels && env->GetDirectBufferCapacity(buffer) >= size) memset(pixels, 0, static_cast<size_t>(size));
}

// Renders |page| with its annotations into an RGBA direct buffer of |width| x |height| pixels.
// |matrix| maps display space (see getPageMatrix) to buffer pixels. The clip rectangle, in
// pixels, is filled with white first; pixels outside it are left untouched.
JNIEXPORT jboolean JNICALL JNI_FN(renderPage)(JNIEnv* env, jclass, jlong page, jobject buffer, jint width,
                                              jint height, jfloatArray matrix, jint clipLeft, jint clipTop,
                                              jint clipRight, jint clipBottom) {
  void* pixels = env->GetDirectBufferAddress(buffer);
  if (!pixels || env->GetDirectBufferCapacity(buffer) < static_cast<jlong>(width) * height * 4) return JNI_FALSE;
  if (clipRight <= clipLeft || clipBottom <= clipTop) return JNI_FALSE;
  FPDF_BITMAP bitmap = FPDFBitmap_CreateEx(width, height, FPDFBitmap_BGRA, pixels, width * 4);
  if (!bitmap) return JNI_FALSE;
  FPDFBitmap_FillRect(bitmap, clipLeft, clipTop, clipRight - clipLeft, clipBottom - clipTop, 0xFFFFFFFF);
  float m[6];
  env->GetFloatArrayRegion(matrix, 0, 6, m);
  FS_MATRIX transform{m[0], m[1], m[2], m[3], m[4], m[5]};
  FS_RECTF clip{static_cast<float>(clipLeft), static_cast<float>(clipTop), static_cast<float>(clipRight),
                static_cast<float>(clipBottom)};
  // REVERSE_BYTE_ORDER writes RGBA, the memory layout of Android's ARGB_8888 bitmaps.
  FPDF_RenderPageBitmapWithMatrix(bitmap, Page(page), &transform, &clip, FPDF_ANNOT | FPDF_REVERSE_BYTE_ORDER);
  FPDFBitmap_Destroy(bitmap);
  return JNI_TRUE;
}

JNIEXPORT jlong JNICALL JNI_FN(loadTextPage)(JNIEnv*, jclass, jlong page) {
  return reinterpret_cast<jlong>(FPDFText_LoadPage(Page(page)));
}

JNIEXPORT void JNICALL JNI_FN(closeTextPage)(JNIEnv*, jclass, jlong textPage) {
  FPDFText_ClosePage(TextPage(textPage));
}

JNIEXPORT jstring JNICALL JNI_FN(getText)(JNIEnv* env, jclass, jlong textPage) {
  int count = std::max(0, FPDFText_CountChars(TextPage(textPage)));
  std::vector<unsigned short> buffer(static_cast<size_t>(count) + 1, 0);
  if (count > 0) FPDFText_GetText(TextPage(textPage), 0, count, buffer.data());
  return env->NewString(reinterpret_cast<const jchar*>(buffer.data()), count);
}

// Returns left, top, right, bottom for every character, sized by the font rather than the
// glyph so a line of text gets boxes of even height. Characters without a box get NaNs.
JNIEXPORT jfloatArray JNICALL JNI_FN(getCharBoxes)(JNIEnv* env, jclass, jlong textPage) {
  int count = std::max(0, FPDFText_CountChars(TextPage(textPage)));
  std::vector<float> boxes(static_cast<size_t>(count) * 4, std::numeric_limits<float>::quiet_NaN());
  for (int i = 0; i < count; ++i) {
    FS_RECTF rect{};
    if (FPDFText_GetLooseCharBox(TextPage(textPage), i, &rect)) {
      boxes[4 * i] = rect.left;
      boxes[4 * i + 1] = rect.top;
      boxes[4 * i + 2] = rect.right;
      boxes[4 * i + 3] = rect.bottom;
    }
  }
  return ToJava(env, boxes);
}

// Describes every annotation on the page as a flat list:
//   count, then per annotation: subtype, flags, left, bottom, right, top,
//   path count, (point count, x, y, x, y, ...) per ink path, quad count, 8 floats per quad.
JNIEXPORT jfloatArray JNICALL JNI_FN(getAnnotations)(JNIEnv* env, jclass, jlong page) {
  FPDF_PAGE p = Page(page);
  int count = std::max(0, FPDFPage_GetAnnotCount(p));
  std::vector<float> out;
  out.push_back(static_cast<float>(count));
  for (int i = 0; i < count; ++i) {
    FPDF_ANNOTATION annot = FPDFPage_GetAnnot(p, i);
    if (!annot) {
      out.insert(out.end(), {-1, 0, 0, 0, 0, 0, 0, 0});
      continue;
    }
    FS_RECTF rect{};
    FPDFAnnot_GetRect(annot, &rect);
    out.push_back(static_cast<float>(FPDFAnnot_GetSubtype(annot)));
    out.push_back(static_cast<float>(FPDFAnnot_GetFlags(annot)));
    out.insert(out.end(), {rect.left, rect.bottom, rect.right, rect.top});

    unsigned long paths = FPDFAnnot_GetSubtype(annot) == FPDF_ANNOT_INK ? FPDFAnnot_GetInkListCount(annot) : 0;
    out.push_back(static_cast<float>(paths));
    for (unsigned long j = 0; j < paths; ++j) {
      unsigned long length = FPDFAnnot_GetInkListPath(annot, j, nullptr, 0);
      std::vector<FS_POINTF> points(length);
      if (length > 0) FPDFAnnot_GetInkListPath(annot, j, points.data(), length);
      out.push_back(static_cast<float>(length));
      for (const FS_POINTF& point : points) out.insert(out.end(), {point.x, point.y});
    }

    size_t quads = FPDFAnnot_CountAttachmentPoints(annot);
    out.push_back(static_cast<float>(quads));
    for (size_t j = 0; j < quads; ++j) {
      FS_QUADPOINTSF q{};
      FPDFAnnot_GetAttachmentPoints(annot, j, &q);
      out.insert(out.end(), {q.x1, q.y1, q.x2, q.y2, q.x3, q.y3, q.x4, q.y4});
    }
    FPDFPage_CloseAnnot(annot);
  }
  return ToJava(env, out);
}

// Adds an ink annotation. |points| holds x, y pairs; a NaN pair starts a new stroke.
JNIEXPORT jint JNICALL JNI_FN(createInk)(JNIEnv* env, jclass, jlong page, jfloatArray points, jint color,
                                         jfloat width) {
  jsize length = env->GetArrayLength(points);
  std::vector<float> values(static_cast<size_t>(length));
  env->GetFloatArrayRegion(points, 0, length, values.data());

  FPDF_ANNOTATION annot = FPDFPage_CreateAnnot(Page(page), FPDF_ANNOT_INK);
  if (!annot) return -1;
  float left = INFINITY, bottom = INFINITY, right = -INFINITY, top = -INFINITY;
  std::vector<FS_POINTF> stroke;
  auto flush = [&]() {
    if (!stroke.empty()) FPDFAnnot_AddInkStroke(annot, stroke.data(), stroke.size());
    stroke.clear();
  };
  for (jsize i = 0; i + 1 < length; i += 2) {
    float x = values[i], y = values[i + 1];
    if (std::isnan(x) || std::isnan(y)) {
      flush();
      continue;
    }
    stroke.push_back({x, y});
    left = std::min(left, x);
    right = std::max(right, x);
    bottom = std::min(bottom, y);
    top = std::max(top, y);
  }
  flush();
  if (left > right) {
    FPDFPage_RemoveAnnot(Page(page), FPDFPage_GetAnnotIndex(Page(page), annot));
    FPDFPage_CloseAnnot(annot);
    return -1;
  }
  SetArgbColor(annot, FPDFANNOT_COLORTYPE_Color, color);
  FPDFAnnot_SetBorder(annot, 0, 0, width);
  float pad = width / 2 + 1;
  SetRect(annot, left - pad, bottom - pad, right + pad, top + pad);
  return Finish(Page(page), annot, FPDF_ANNOT_FLAG_PRINT);
}

// Adds a square or circle annotation filling the given rectangle. A |fill| with zero alpha
// leaves the inside empty.
JNIEXPORT jint JNICALL JNI_FN(createShape)(JNIEnv*, jclass, jlong page, jint subtype, jfloat left, jfloat bottom,
                                           jfloat right, jfloat top, jint stroke, jint fill, jfloat width) {
  FPDF_ANNOTATION annot = FPDFPage_CreateAnnot(Page(page), subtype);
  if (!annot) return -1;
  SetRect(annot, left, bottom, right, top);
  SetArgbColor(annot, FPDFANNOT_COLORTYPE_Color, stroke);
  if ((static_cast<uint32_t>(fill) >> 24) != 0) SetArgbColor(annot, FPDFANNOT_COLORTYPE_InteriorColor, fill);
  FPDFAnnot_SetBorder(annot, 0, 0, width);
  return Finish(Page(page), annot, FPDF_ANNOT_FLAG_PRINT);
}

// Adds a highlight, underline, squiggly or strikeout annotation. |quads| holds 8 floats per
// quad, ordered top-left, top-right, bottom-left, bottom-right.
JNIEXPORT jint JNICALL JNI_FN(createMarkup)(JNIEnv* env, jclass, jlong page, jint subtype, jfloatArray quads,
                                            jint color) {
  jsize length = env->GetArrayLength(quads);
  if (length < 8) return -1;
  std::vector<float> q(static_cast<size_t>(length));
  env->GetFloatArrayRegion(quads, 0, length, q.data());
  FPDF_ANNOTATION annot = FPDFPage_CreateAnnot(Page(page), subtype);
  if (!annot) return -1;
  float left = INFINITY, bottom = INFINITY, right = -INFINITY, top = -INFINITY;
  for (jsize i = 0; i + 7 < length; i += 8) {
    FS_QUADPOINTSF quad{q[i], q[i + 1], q[i + 2], q[i + 3], q[i + 4], q[i + 5], q[i + 6], q[i + 7]};
    FPDFAnnot_AppendAttachmentPoints(annot, &quad);
    for (int k = 0; k < 8; k += 2) {
      left = std::min(left, q[i + k]);
      right = std::max(right, q[i + k]);
      bottom = std::min(bottom, q[i + k + 1]);
      top = std::max(top, q[i + k + 1]);
    }
  }
  SetRect(annot, left, bottom, right, top);
  SetArgbColor(annot, FPDFANNOT_COLORTYPE_Color, color);
  return Finish(Page(page), annot, FPDF_ANNOT_FLAG_PRINT);
}

// Adds a sticky note whose icon's top-left corner is at (x, y).
JNIEXPORT jint JNICALL JNI_FN(createNote)(JNIEnv* env, jclass, jlong page, jfloat x, jfloat y, jstring contents,
                                          jint color) {
  FPDF_ANNOTATION annot = FPDFPage_CreateAnnot(Page(page), FPDF_ANNOT_TEXT);
  if (!annot) return -1;
  const float size = 20;
  SetRect(annot, x, y - size, x + size, y);
  SetArgbColor(annot, FPDFANNOT_COLORTYPE_Color, color | 0xFF000000);
  std::vector<FPDF_WCHAR> text = ToWide(env, contents);
  FPDFAnnot_SetStringValue(annot, "Contents", text.data());
  return Finish(Page(page), annot, FPDF_ANNOT_FLAG_PRINT | FPDF_ANNOT_FLAG_NOZOOM | FPDF_ANNOT_FLAG_NOROTATE);
}

// Adds a stamp annotation showing an image. |rgba| holds |width| x |height| RGBA pixels.
JNIEXPORT jint JNICALL JNI_FN(createImageStamp)(JNIEnv* env, jclass, jlong doc, jlong page, jobject rgba,
                                                jint width, jint height, jfloat left, jfloat bottom,
                                                jfloat right, jfloat top) {
  auto* pixels = static_cast<unsigned char*>(env->GetDirectBufferAddress(rgba));
  if (!pixels || env->GetDirectBufferCapacity(rgba) < static_cast<jlong>(width) * height * 4) return -1;
  std::vector<unsigned char> bgra(static_cast<size_t>(width) * height * 4);
  for (size_t i = 0; i < bgra.size(); i += 4) {
    bgra[i] = pixels[i + 2];
    bgra[i + 1] = pixels[i + 1];
    bgra[i + 2] = pixels[i];
    bgra[i + 3] = pixels[i + 3];
  }
  FPDF_BITMAP bitmap = FPDFBitmap_CreateEx(width, height, FPDFBitmap_BGRA, bgra.data(), width * 4);
  if (!bitmap) return -1;
  FPDF_PAGEOBJECT image = FPDFPageObj_NewImageObj(Doc(doc));
  bool ok = image && FPDFImageObj_SetBitmap(nullptr, 0, image, bitmap);
  FPDFBitmap_Destroy(bitmap);
  if (!ok) {
    if (image) FPDFPageObj_Destroy(image);
    return -1;
  }
  float l = std::min(left, right), r = std::max(left, right);
  float b = std::min(bottom, top), t = std::max(bottom, top);
  FPDFImageObj_SetMatrix(image, r - l, 0, 0, t - b, l, b);

  FPDF_ANNOTATION annot = FPDFPage_CreateAnnot(Page(page), FPDF_ANNOT_STAMP);
  if (!annot) {
    FPDFPageObj_Destroy(image);
    return -1;
  }
  SetRect(annot, l, b, r, t);
  if (!FPDFAnnot_AppendObject(annot, image)) {
    FPDFPageObj_Destroy(image);
    FPDFPage_RemoveAnnot(Page(page), FPDFPage_GetAnnotIndex(Page(page), annot));
    FPDFPage_CloseAnnot(annot);
    return -1;
  }
  return Finish(Page(page), annot, FPDF_ANNOT_FLAG_PRINT);
}

JNIEXPORT jboolean JNICALL JNI_FN(setAnnotationHidden)(JNIEnv*, jclass, jlong page, jint index, jboolean hidden) {
  FPDF_ANNOTATION annot = FPDFPage_GetAnnot(Page(page), index);
  if (!annot) return JNI_FALSE;
  int flags = FPDFAnnot_GetFlags(annot);
  flags = hidden ? (flags | FPDF_ANNOT_FLAG_HIDDEN) : (flags & ~FPDF_ANNOT_FLAG_HIDDEN);
  FPDF_BOOL ok = FPDFAnnot_SetFlags(annot, flags);
  FPDFPage_CloseAnnot(annot);
  return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL JNI_FN(getAnnotationContents)(JNIEnv* env, jclass, jlong page, jint index) {
  FPDF_ANNOTATION annot = FPDFPage_GetAnnot(Page(page), index);
  if (!annot) return nullptr;
  unsigned long bytes = FPDFAnnot_GetStringValue(annot, "Contents", nullptr, 0);
  std::vector<FPDF_WCHAR> buffer(std::max<unsigned long>(bytes / 2, 1), 0);
  if (bytes > 0) FPDFAnnot_GetStringValue(annot, "Contents", buffer.data(), bytes);
  FPDFPage_CloseAnnot(annot);
  jsize length = bytes >= 2 ? static_cast<jsize>(bytes / 2 - 1) : 0;
  return env->NewString(reinterpret_cast<const jchar*>(buffer.data()), length);
}

JNIEXPORT jboolean JNICALL JNI_FN(setAnnotationContents)(JNIEnv* env, jclass, jlong page, jint index,
                                                         jstring contents) {
  FPDF_ANNOTATION annot = FPDFPage_GetAnnot(Page(page), index);
  if (!annot) return JNI_FALSE;
  std::vector<FPDF_WCHAR> text = ToWide(env, contents);
  FPDF_BOOL ok = FPDFAnnot_SetStringValue(annot, "Contents", text.data());
  FPDFPage_CloseAnnot(annot);
  return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL JNI_FN(removeAnnotation)(JNIEnv*, jclass, jlong page, jint index) {
  return FPDFPage_RemoveAnnot(Page(page), index) ? JNI_TRUE : JNI_FALSE;
}

// Writes the document to |fd|. An incremental save copies the original file unchanged and
// appends the edits, which is fast and leaves the original bytes intact.
JNIEXPORT jboolean JNICALL JNI_FN(saveDocument)(JNIEnv*, jclass, jlong doc, jint fd, jboolean incremental) {
  FdWriter writer{};
  writer.base.version = 1;
  writer.base.WriteBlock = WriteBlock;
  writer.fd = fd;
  writer.ok = true;
  FPDF_BOOL ok = FPDF_SaveAsCopy(Doc(doc), &writer.base, incremental ? FPDF_INCREMENTAL : FPDF_NO_INCREMENTAL);
  return ok && writer.ok ? JNI_TRUE : JNI_FALSE;
}

// Writes a copy of the document whose visible, printable annotations are merged into the page
// content, for printers and viewers that ignore annotations. The open document is unchanged
// apart from gaining appearance streams for annotations that had none.
JNIEXPORT jboolean JNICALL JNI_FN(writeFlattenedCopy)(JNIEnv*, jclass, jlong doc, jint fd) {
  FPDF_DOCUMENT source = Doc(doc);
  int count = FPDF_GetPageCount(source);
  // Flattening uses appearance streams, which PDFium creates when it first draws an annotation.
  for (int i = 0; i < count; ++i) {
    FPDF_PAGE page = FPDF_LoadPage(source, i);
    if (!page) continue;
    if (FPDFPage_GetAnnotCount(page) > 0) {
      FPDF_BITMAP bitmap = FPDFBitmap_Create(1, 1, 0);
      if (bitmap) {
        FPDF_RenderPageBitmap(bitmap, page, 0, 0, 1, 1, 0, FPDF_ANNOT);
        FPDFBitmap_Destroy(bitmap);
      }
    }
    FPDF_ClosePage(page);
  }

  FPDF_DOCUMENT copy = FPDF_CreateNewDocument();
  if (!copy) return JNI_FALSE;
  bool ok = FPDF_ImportPagesByIndex(copy, source, nullptr, 0, 0);
  for (int i = 0; ok && i < FPDF_GetPageCount(copy); ++i) {
    FPDF_PAGE page = FPDF_LoadPage(copy, i);
    if (!page) {
      ok = false;
      break;
    }
    if (FPDFPage_Flatten(page, FLAT_PRINT) == FLATTEN_FAIL) ok = false;
    FPDF_ClosePage(page);
  }
  if (ok) {
    FdWriter writer{};
    writer.base.version = 1;
    writer.base.WriteBlock = WriteBlock;
    writer.fd = fd;
    writer.ok = true;
    ok = FPDF_SaveAsCopy(copy, &writer.base, FPDF_NO_INCREMENTAL) && writer.ok;
  }
  FPDF_CloseDocument(copy);
  return ok ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
