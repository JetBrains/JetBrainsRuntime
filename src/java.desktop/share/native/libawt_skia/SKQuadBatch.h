/*
 * Copyright 2026 JetBrains s.r.o.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

#ifndef SKQuadBatch_h_Included
#define SKQuadBatch_h_Included

#include "include/core/SkCanvas.h"
#include "include/core/SkRect.h"
#include "include/core/SkColor.h"
#include "include/core/SkImage.h"
#include "include/core/SkPaint.h"
#include "include/core/SkSamplingOptions.h"
#include "include/core/SkShader.h"
#include "include/core/SkVertices.h"
#include "jni.h"


#include <algorithm>
#include <array>
// ReSharper disable once CppUnusedIncludeDirective - floorf and ceilf are used here
#include <cmath>
#include <vector>

// Quads of one paint drawn as a single mesh. Every Graphite draw costs about
// 2 us of CPU and has its own paint key, so spans, scanlines, Bresenham runs,
// rect fills and outlines, non-AA parallelograms, and the glyph and mask
// sprites are collected here instead. A mesh is rasterized with the
// pixel-center rule and no coverage, which is what Java2D's non-AA primitives
// specify (Graphite would anti-alias anything not pixel-aligned). Without an
// atlas the paint's shader is sampled in canvas coordinates; with an atlas the
// quads carry texture coordinates and the atlas is the paint's shader: an
// alpha-only atlas takes the paint color, an RGB atlas feeds the blender.
// Two draws of every mesh instead of one, for sources that blend per color
// channel without reading the destination (LCD text as DirectWrite composites
// it): each pass gets its blend mode and a shader built over the atlas shader
// for the batch's paint (its color). Implemented by what composites so
// (SKTextPipe's LCD passes), given to SKQuadBatch::begin.
enum class SKQuadBatchPass { First, Second };

// A vertex of a batch whose passes take the color per vertex, as their mesh programs read it.
struct SKMeshVertex {
    SkPoint position;
    SkPoint atlasPosition;
    std::array<uint8_t, 4> color;   // R, G, B, A (kUByte4_unorm)
};
static_assert(sizeof(SKMeshVertex) == 20, "the mesh programs' stride");

class SKQuadBatchTwoPass {
public:
    // The shader of the pass over the atlas shader, for the batch's paint.
    [[nodiscard]] virtual sk_sp<SkShader> passShader(SKQuadBatchPass pass, const sk_sp<SkShader> &atlas,
                                                     const SkPaint &paint) const = 0;
    [[nodiscard]] virtual SkBlendMode passBlend(SKQuadBatchPass pass) const = 0;
    // Part of the batch key: what else the shaders depend on (the LCD contrast).
    [[nodiscard]] virtual int passKey() const = 0;
    // The passes take the color per vertex (drawPasses) rather than from the batch's paint (passShader): a
    // batch then merges colors as a plain color batch does, and a color change does not draw it.
    [[nodiscard]] virtual bool colorPerVertex() const { return false; }
    // Both passes over one mesh whose vertices carry their color (colorPerVertex), with the shaders passShader
    // gave for the batch's first and second pass; `bounds` holds the vertices' positions.
    virtual void drawPasses(SkCanvas *, const sk_sp<SkShader> &, const sk_sp<SkShader> &, SkSpan<const SKMeshVertex>,
                            const SkRect &, SkSpan<const uint16_t>) const {}

protected:
    ~SKQuadBatchTwoPass() = default;
};

// What the owner of a batch does before the batch's draws (SKQuadBatch::setObserver): the
// operations run, in this order, whenever a batch holding quads draws, whoever triggers the
// draw (a flush, a full batch). The caches whose atlases the batches sample implement it.
class SKQuadBatchObserver {
public:
    // First. The glyph caches upload their staged atlas rows here: an upload is only ordered
    // ahead of the destination's pass if a draw sampling the atlas is recorded after it.
    virtual void beforeUpload() {}
    // Right before the meshes are drawn. The mask cache uploads its staged atlas cells here.
    virtual void beforeDraw() {}

protected:
    ~SKQuadBatchObserver() = default;
};

class SKQuadBatch {
public:
    static constexpr size_t VERTICES_PER_QUAD = 4;
    static constexpr size_t INDICES_PER_QUAD = 6;   // two triangles
    // The two triangles of a quad, as offsets from its first vertex.
    static constexpr std::array<uint16_t, INDICES_PER_QUAD> QUAD_INDICES = {0, 1, 2, 0, 2, 3};
    // A frame's worth of glyphs or tiles without a reallocation.
    static constexpr size_t RESERVED_QUADS = 1024;
    // The vertices of one mesh, well below the 16-bit indices' limit: every draw copies its mesh into a new
    // SkVertices, which Graphite frees after recording it, and at the limit (about 1 MB with colors) the heap
    // takes each copy fresh from the OS and returns it, page faults and zero-fill included (a third of a
    // span-heavy frame). 8192 vertices are at most 190 KB, whatever the mesh carries, for one more draw
    // (about 2 us) per 2048 quads.
    static constexpr size_t MAX_VERTICES = 8192;
    // The indices of every mesh, for the most quads one holds: a mesh's quads are its vertices four by four, so
    // its indices are the first INDICES_PER_QUAD per quad of these, and the quads add none of their own.
    static constexpr std::array<uint16_t, MAX_VERTICES / VERTICES_PER_QUAD * INDICES_PER_QUAD> MESH_INDICES = [] {
        std::array<uint16_t, MAX_VERTICES / VERTICES_PER_QUAD * INDICES_PER_QUAD> indices{};
        for (size_t quad = 0; quad < MAX_VERTICES / VERTICES_PER_QUAD; quad++) {
            for (size_t corner = 0; corner < INDICES_PER_QUAD; corner++) {
                indices[quad * INDICES_PER_QUAD + corner] =
                        static_cast<uint16_t>(quad * VERTICES_PER_QUAD + QUAD_INDICES[corner]);
            }
        }
        return indices;
    }();

    SKQuadBatch() {
        m_base.positions.reserve(VERTICES_PER_QUAD * RESERVED_QUADS);
        m_base.texCoords.reserve(VERTICES_PER_QUAD * RESERVED_QUADS);
        m_base.colors.reserve(VERTICES_PER_QUAD * RESERVED_QUADS);
    }

    // Starts (or continues) a batch for canvas/paint/atlas; a different triple
    // draws the open batch first. A plain color paint (a blend mode, no
    // shader or runtime blender) does not end a batch when only its color
    // differs: from the second color on, the color travels per vertex and the
    // mesh paint is white, so tiles, glyphs and plain quads (spans, runs, rect
    // fills and outlines, lines) of many colors share one draw, and an atlas
    // batch one upload of the cells staged for them. A batch of one color
    // carries no color data. Two passes that take the color per vertex (the LCD
    // passes, SKQuadBatchTwoPass::colorPerVertex) merge colors too, from the
    // first quad on; a blender that takes the color as a uniform (XOR) and the
    // other passes keep a batch per color. For plain quads the trade depends on the
    // GPU: on the Parallels VM's paravirtual D3D11 a colored-vertex mesh was
    // slower than separate single-color draws; on an RTX 3080 Ti
    // the separate draws are the cost (about 0.56 us of recording each), and
    // merging makes small primitives of many colors 2.6 to 2.8x faster, with
    // span-heavy fills (dozens of wide spans per primitive, RenderPerfTest
    // FlatQuad) about 11 % slower for the colors they carry.
    void begin(SkCanvas *newCanvas, const SkPaint &newPaint, const sk_sp<SkImage> &atlas = nullptr,
               const SKQuadBatchTwoPass *passes = nullptr) {
        // A runtime blender (XOR) reads the destination. Graphite on Dawn reads
        // it from a copy taken before the draw, so overlapping quads of one draw
        // would all see the state before any of them (a crossing of two XOR
        // strokes stays XORed once). Two passes over one mesh are not sequential
        // either (both quads' second passes add to the product of their first:
        // the second of two overlapping LCD glyphs loses the first's coverage).
        // Such quads go to mesh layers drawn after the quads they overlap (push()).
        m_splitOnOverlap = !newPaint.asBlendMode().has_value() || passes != nullptr;
        const bool passColors = passes != nullptr && passes->colorPerVertex();
        const bool mergeColors = passColors
                                 || (passes == nullptr && newPaint.getShader() == nullptr
                                     && newPaint.asBlendMode().has_value() && newPaint.getColorFilter() == nullptr
                                     && newPaint.getMaskFilter() == nullptr);
        // begin() runs per primitive (thousands per frame): no paint copy on the
        // plain path; with merged colors the key is the paint in white
        bool same = sameTarget(newCanvas, atlas, passes);
        if (same) {
            if (mergeColors) {
                SkPaint key = newPaint;
                key.setColor(SK_ColorWHITE);
                same = m_paint == key;
            } else {
                same = m_paint == newPaint;
            }
        }
        if (same) {
            if (mergeColors && newPaint.getColor() != m_color) {
                if (!m_colorPerVertex) {   // promote: the quads so far all have the first color
                    m_base.colors.assign(m_base.positions.size(), m_color);
                    m_colorPerVertex = true;
                }
                m_color = newPaint.getColor();
            }
            return;
        }
        flush();
        m_canvas = newCanvas;
        // what of a quad can be visible: the overlap extents are clipped to it (the clip does not change while a
        // batch is open, a clip change draws the batches first)
        m_clipBounds = m_splitOnOverlap ? newCanvas->getLocalClipBounds() : SkRect::MakeEmpty();
        m_paint = newPaint;
        if (mergeColors) {
            m_paint.setColor(SK_ColorWHITE);   // the color is not part of the key
        }
        m_color = newPaint.getColor();
        m_colorPerVertex = passColors;   // passes that take the color per vertex take it from the first quad on
        m_meshVertices = passColors;
        m_atlasImage = atlas;
        m_twoPass = passes;
        m_twoPassKey = passKeyOf(passes);
        m_meshPaint = newPaint;
        if (atlas) {
            // the atlas paints of the batch's last few (atlas, paint, passes), most recent first: a batch begun again
            // for a color it had (the LCD two-pass batches change color with every token) reuses the shaders built
            // for it instead of building the atlas shader and the two passes' runtime shaders again
            const uint32_t atlasID = atlas->uniqueID();
            for (size_t cached = 0; cached < m_paintCache.size(); cached++) {
                const auto &[entryAtlasID, entryPasses, entryPassKey, entryKey, entryMeshPaint, entrySecondPaint] =
                        m_paintCache[cached];
                if (entryAtlasID == atlasID && entryPasses == passes && entryPassKey == m_twoPassKey
                    && entryKey == newPaint) {
                    m_meshPaint = entryMeshPaint;
                    m_secondPaint = entrySecondPaint;
                    std::rotate(m_paintCache.begin(), m_paintCache.begin() + static_cast<ptrdiff_t>(cached),
                                m_paintCache.begin() + static_cast<ptrdiff_t>(cached) + 1);
                    return;
                }
            }
            sk_sp<SkShader> atlasShader = atlas->makeShader(SkTileMode::kClamp, SkTileMode::kClamp,
                                                            SkSamplingOptions(SkFilterMode::kNearest));
            if (passes != nullptr) {
                m_meshPaint.setShader(passes->passShader(SKQuadBatchPass::First, atlasShader, newPaint));
                m_meshPaint.setBlendMode(passes->passBlend(SKQuadBatchPass::First));
                m_secondPaint = newPaint;
                m_secondPaint.setShader(passes->passShader(SKQuadBatchPass::Second, atlasShader, newPaint));
                m_secondPaint.setBlendMode(passes->passBlend(SKQuadBatchPass::Second));
            } else {
                m_meshPaint.setShader(std::move(atlasShader));
            }
            if (m_paintCache.size() == PAINT_CACHE_SIZE) {
                m_paintCache.pop_back();
            }
            m_paintCache.insert(m_paintCache.begin(),
                                PaintCacheEntry{.atlasID = atlasID, .passes = passes, .passKey = m_twoPassKey,
                                                .key = newPaint, .meshPaint = m_meshPaint,
                                                .secondPaint = m_secondPaint});
        }
    }

    [[nodiscard]] bool active() const { return m_canvas != nullptr; }
    // Begun and holding quads: flush() draws something.
    [[nodiscard]] bool pending() const { return m_canvas != nullptr && m_base.vertexCount() > 0; }

    // Begun on this canvas, atlas and passes (begin() for another paint of them would draw the batch).
    [[nodiscard]] bool sameTarget(const SkCanvas *otherCanvas, const sk_sp<SkImage> &atlas,
                                  const SKQuadBatchTwoPass *passes) const {
        return m_canvas == otherCanvas && m_atlasImage.get() == atlas.get() && m_twoPass == passes
               && m_twoPassKey == passKeyOf(passes);
    }

    // The batch's paint is `otherPaint` (for batches that do not merge colors: two passes, blenders).
    [[nodiscard]] bool samePaint(const SkPaint &otherPaint) const { return m_paint == otherPaint; }

    // A pending quad's overlap extent intersects `rect` (tracked under splitOnOverlap only).
    [[nodiscard]] bool overlaps(const SkRect &rect) const {
        if (m_canvas == nullptr || rect.isEmpty()) {
            return false;
        }
        if (!SkRect::Intersects(m_tracked, rect)) {
            return false;   // nowhere near the batch's quads
        }
        if (m_base.overlaps(rect)) {
            return true;
        }
        for (size_t layerIndex = 0; layerIndex < m_layerCount; layerIndex++) {
            if (m_layers[layerIndex].overlaps(rect)) {
                return true;
            }
        }
        return false;
    }

    // A pending quad of another color than `color` has an overlap extent that intersects `rect`.
    [[nodiscard]] bool overlapsOtherColor(const SkRect &rect, const SkColor color) const {
        if (m_canvas == nullptr || rect.isEmpty() || !SkRect::Intersects(m_tracked, rect)) {
            return false;
        }
        if (m_base.overlap(rect, color) == Mesh::Overlap::OtherColor) {
            return true;
        }
        for (size_t layerIndex = 0; layerIndex < m_layerCount; layerIndex++) {
            if (m_layers[layerIndex].overlap(rect, color) == Mesh::Overlap::OtherColor) {
                return true;
            }
        }
        return false;
    }

    // The quads carry their colors (a plain batch of several colors, or passes that take the color per vertex).
    [[nodiscard]] bool colorPerVertex() const { return m_colorPerVertex; }

    // Axis-aligned sprite from the atlas at (atlasX, atlasY). `ink`, if given, is the
    // part of the sprite that carries coverage, relative to its origin: the
    // extent the overlap test uses (glyph images are padded; neighbors whose
    // boxes touch rarely have overlapping ink).
    // The sizes and atlas cells are integers; the position is where the text pipe or the mask cache put it.
    void addSprite(const float x, const float y, const int width, const int height, const int atlasX, const int atlasY,
                   const SkIRect *ink = nullptr) {
        const Corners positions = corners(SkRect::MakeXYWH(x, y, static_cast<float>(width), static_cast<float>(height)));
        const Corners texCoords = corners(SkRect::Make(SkIRect::MakeXYWH(atlasX, atlasY, width, height)));
        if (ink != nullptr) {
            const SkRect extent = SkRect::Make(*ink).makeOffset(x, y);
            push(positions.data(), texCoords.data(), &extent);
        } else {
            push(positions.data(), texCoords.data());
        }
    }

    // Integer rect [left, right) x [top, bottom), as spans and runs are given.
    void addRect(const jint left, const jint top, const jint right, const jint bottom) {
        if (right <= left || bottom <= top) {
            return;
        }
        const auto leftX = static_cast<float>(left), topY = static_cast<float>(top);
        const auto rightX = static_cast<float>(right), bottomY = static_cast<float>(bottom);
        const Corners positions = {{{.fX = leftX, .fY = topY}, {.fX = rightX, .fY = topY},
                                    {.fX = rightX, .fY = bottomY}, {.fX = leftX, .fY = bottomY}}};
        push(positions.data(), nullptr);
    }

    void addQuad(const SkPoint corners[4]) {
        push(corners, nullptr);
    }

    // Outer quad minus inner quad (same corner order): the four side quads.
    void addRing(const SkPoint outer[4], const SkPoint inner[4]) {
        for (size_t corner = 0; corner < VERTICES_PER_QUAD; corner++) {
            const size_t next = (corner + 1) % VERTICES_PER_QUAD;
            const Corners side = {{outer[corner], outer[next], inner[next], inner[corner]}};
            push(side.data(), nullptr);
        }
    }

    // The batch's owner, told about its draws (SKQuadBatchObserver); null: none. Set once, by the owner.
    void setObserver(SKQuadBatchObserver *observer) { m_observer = observer; }

    // Draws what is queued and closes the batch. A batch not begun (never, or not since its last flush)
    // holds nothing, since every add follows a begin() and a flush leaves the batch empty: there is
    // nothing to draw or clear (the backend flushes every batch of a context before each canvas draw).
    void flush() {
        if (m_canvas == nullptr) {
            return;
        }
        drawPending();
        m_canvas = nullptr;
        m_atlasImage.reset();
    }

    // Draws what is queued, and drops the paints the batch keeps until its next begin (its key, the mesh
    // paints, the atlas paints of the paint cache): they may hold images of a context being disposed (a
    // texture paint's), which must not outlive it.
    void forgetPaints() {
        flush();
        m_paint = SkPaint();
        m_meshPaint = SkPaint();
        m_secondPaint = SkPaint();
        m_paintCache.clear();
    }

private:
    using Corners = std::array<SkPoint, VERTICES_PER_QUAD>;

    // The corners of a rect in the order the quads take them: top left, top right, bottom right, bottom left.
    static Corners corners(const SkRect &rect) {
        return {{{.fX = rect.fLeft, .fY = rect.fTop}, {.fX = rect.fRight, .fY = rect.fTop},
                 {.fX = rect.fRight, .fY = rect.fBottom}, {.fX = rect.fLeft, .fY = rect.fBottom}}};
    }

    static int passKeyOf(const SKQuadBatchTwoPass *passes) {
        return passes != nullptr ? passes->passKey() : 0;
    }

    // The vertices of one draw. While splitOnOverlap, a quad that overlaps a
    // pending quad of the base goes to the layer after the last one it overlaps
    // instead of ending the batch: within a layer no two quads overlap, so one
    // draw (or one pass pair) composes them correctly. The layers are drawn in
    // order, so such a quad follows every quad it overlaps; a quad overlapping
    // only layers' quads stays in the base, drawn before them, which the users
    // allow (two draws of one color compose the same in either order, the LCD
    // passes and XOR alike; only overlap within one draw would not). A line of
    // text is one or two draws rather than one per glyph. The overlap extents
    // are kept in a hashed grid of 64-pixel cells, so a test touches the few
    // quads nearby.
    struct Mesh {
        static constexpr int CELL_SHIFT = 6;   // 64-pixel grid cells
        static constexpr int BUCKET_COUNT = 64;    // a 512x512 region of cells before the hash wraps
        static constexpr int BUCKET_MASK = BUCKET_COUNT - 1;   // BUCKET_COUNT is a power of two
        // The cell hash: odd multipliers, so that BUCKET_COUNT cells of a row or column reach every bucket.
        static constexpr int HASH_MULTIPLIER_X = 7;
        static constexpr int HASH_MULTIPLIER_Y = 13;
        // Coordinates are clamped to these before the int conversion, which keeps it defined whatever arrives
        // (the extents are clipped to the batch's clip bounds in push()); +-2^30, in whole cells.
        static constexpr float MIN_COORDINATE = -1073741824.0f;
        static constexpr float MAX_COORDINATE = 1073741760.0f;

        std::vector<SkPoint> positions;
        std::vector<SkPoint> texCoords;
        std::vector<SkColor> colors;   // per vertex, when the batch's colors travel per vertex
        // Instead of the three above, where the passes take the color per vertex: the vertices as their mesh
        // programs read them, and the bounds of their positions.
        std::vector<SKMeshVertex> vertices;
        SkRect vertexBounds = SkRect::MakeEmpty();
        // A tracked extent and its quad's color, in every bucket of a cell it touches: a test scans a bucket's
        // entries in order instead of looking each up.
        struct Tracked {
            SkRect rect;
            SkColor color;
        };
        size_t trackedCount = 0;   // the extents tracked (each in one or more buckets)
        std::vector<Tracked> buckets[BUCKET_COUNT];   // by grid cell

        [[nodiscard]] size_t vertexCount() const { return positions.size() + vertices.size(); }

        // A quad as the passes' mesh programs read it: written in place, so that the vertices need no
        // interleaving when the mesh draws; the quad's corners extend the bounds.
        void addMeshVertices(const SkPoint quadPositions[4], const SkPoint *quadAtlasPositions, const SkColor color) {
            const std::array<uint8_t, 4> rgba = {static_cast<uint8_t>(SkColorGetR(color)),
                                                 static_cast<uint8_t>(SkColorGetG(color)),
                                                 static_cast<uint8_t>(SkColorGetB(color)),
                                                 static_cast<uint8_t>(SkColorGetA(color))};
            float left = quadPositions[0].fX, top = quadPositions[0].fY, right = left, bottom = top;
            for (size_t corner = 0; corner < VERTICES_PER_QUAD; corner++) {
                const SkPoint position = quadPositions[corner];
                vertices.push_back(SKMeshVertex{
                        .position = position,
                        .atlasPosition = quadAtlasPositions != nullptr ? quadAtlasPositions[corner] : SkPoint{},
                        .color = rgba});
                left = std::min(left, position.fX);
                top = std::min(top, position.fY);
                right = std::max(right, position.fX);
                bottom = std::max(bottom, position.fY);
            }
            if (vertices.size() == VERTICES_PER_QUAD) {
                vertexBounds.setLTRB(left, top, right, bottom);
            } else {
                vertexBounds.setLTRB(std::min(vertexBounds.fLeft, left), std::min(vertexBounds.fTop, top),
                                     std::max(vertexBounds.fRight, right), std::max(vertexBounds.fBottom, bottom));
            }
        }

        void clear() {
            positions.clear();
            texCoords.clear();
            colors.clear();
            vertices.clear();
            vertexBounds.setEmpty();
            trackedCount = 0;
            for (auto &bucket : buckets) {
                bucket.clear();
            }
        }

        // Since the hash wraps every BUCKET_COUNT cells in either direction, BUCKET_COUNT cells of a row or
        // column reach every bucket that row or column can.
        static int cellOf(const float coordinate) {
            return static_cast<int>(std::clamp(coordinate, MIN_COORDINATE, MAX_COORDINATE)) >> CELL_SHIFT;
        }
        // Visits the buckets of the cells `rect` touches until `visit` returns false.
        template <typename Visitor> static void cells(const SkRect &rect, Visitor &&visit) {
            const int firstColumn = cellOf(floorf(rect.fLeft)), firstRow = cellOf(floorf(rect.fTop));
            const int lastColumn = std::min(cellOf(ceilf(rect.fRight) - 1), firstColumn + BUCKET_COUNT - 1);
            const int lastRow = std::min(cellOf(ceilf(rect.fBottom) - 1), firstRow + BUCKET_COUNT - 1);
            for (int row = firstRow; row <= lastRow; row++) {
                for (int column = firstColumn; column <= lastColumn; column++) {
                    const int hash = column * HASH_MULTIPLIER_X + row * HASH_MULTIPLIER_Y;
                    if (!visit(hash & BUCKET_MASK)) {
                        return;
                    }
                }
            }
        }

        void addBounds(const SkRect &rect, const SkColor color) {
            trackedCount++;
            cells(rect, [&](const int bucket) {
                buckets[bucket].push_back(Tracked{.rect = rect, .color = color});
                return true;
            });
        }

        [[nodiscard]] bool overlaps(const SkRect &rect) const {
            bool hit = false;
            cells(rect, [&](const int bucket) {
                for (const Tracked &tracked : buckets[bucket]) {
                    if (SkRect::Intersects(tracked.rect, rect)) {
                        hit = true;
                        return false;
                    }
                }
                return true;
            });
            return hit;
        }

        enum class Overlap { None, SameColor, OtherColor };
        // Whether a tracked extent intersects `rect`, and whether one of them has another color than `color`.
        [[nodiscard]] Overlap overlap(const SkRect &rect, const SkColor color) const {
            auto result = Overlap::None;
            cells(rect, [&](const int bucket) {
                for (const Tracked &tracked : buckets[bucket]) {
                    if (SkRect::Intersects(tracked.rect, rect)) {
                        if (tracked.color != color) {
                            result = Overlap::OtherColor;   // decides it: no other extent can change that
                            return false;
                        }
                        result = Overlap::SameColor;
                    }
                }
                return true;
            });
            return result;
        }
    };

    // Under splitOnOverlap the base layer is drawn once it holds this many
    // quads: bounds the grid's occupancy.
    static constexpr size_t MAX_OVERLAP_TESTED = 1024;

    void push(const SkPoint positions[4], const SkPoint *texCoords, const SkRect *extent = nullptr) {
        // (The quads draw under the canvas clip of the moment: a clip change draws the batches first.)
        Mesh *target = &m_base;
        if (m_splitOnOverlap) {
            // The inked extent suffices for two passes (a pixel without coverage
            // is multiplied by one and added nothing). A blender that reads a
            // copy of the destination writes the stale copy back wherever its
            // quad has no coverage, so there the whole quad counts.
            SkRect bounds;
            if (extent != nullptr && m_twoPass != nullptr) {
                bounds = *extent;
            } else {
                bounds.setBounds(SkSpan(positions, VERTICES_PER_QUAD));
            }
            // only the visible part can overlap anything (a fill of 10^6 px covers 10^8 grid cells unclipped);
            // a quad entirely outside the clip draws nothing and is not tracked
            if (!bounds.intersect(m_clipBounds)) {
                bounds.setEmpty();
            }
            if (m_base.trackedCount >= MAX_OVERLAP_TESTED) {
                drawPending();
            }
            if (!bounds.isEmpty()) {
                // the layer after the last one holding a quad this one overlaps
                size_t depth = 0;
                if (!m_colorPerVertex) {
                    if (m_base.overlaps(bounds)) {
                        depth = 1;
                        for (size_t layerIndex = 0; layerIndex < m_layerCount; layerIndex++) {
                            if (m_layers[layerIndex].overlaps(bounds)) {
                                depth = layerIndex + 2;
                            }
                        }
                    }
                } else {
                    // Quads of other colors do not commute where they overlap, in either order: such a quad draws
                    // the batch first (as a color change does where the color is the batch's), so that the
                    // overlaps the layers order are of one color only, as for a batch of one color.
                    const Mesh::Overlap baseOverlap = m_base.overlap(bounds, m_color);
                    bool otherColor = baseOverlap == Mesh::Overlap::OtherColor;
                    if (baseOverlap != Mesh::Overlap::None) {
                        depth = 1;
                    }
                    for (size_t layerIndex = 0; layerIndex < m_layerCount && !otherColor; layerIndex++) {
                        const Mesh::Overlap layerOverlap = m_layers[layerIndex].overlap(bounds, m_color);
                        otherColor = layerOverlap == Mesh::Overlap::OtherColor;
                        if (layerOverlap != Mesh::Overlap::None && depth > 0) {
                            depth = layerIndex + 2;
                        }
                    }
                    if (otherColor) {
                        drawPending();
                        depth = 0;
                    }
                }
                target = layer(depth);
                if (target->vertexCount() + VERTICES_PER_QUAD > MAX_VERTICES) {
                    drawPending();
                    target = &m_base;
                }
                target->addBounds(bounds, m_color);
                m_tracked.join(bounds);
            } else if (m_base.vertexCount() + VERTICES_PER_QUAD > MAX_VERTICES) {
                drawPending();   // untracked quads count against the mesh's vertices too
            }
            if (m_meshVertices) {   // passes always split on overlap
                target->addMeshVertices(positions, texCoords, m_color);
                return;
            }
        } else if (m_base.positions.size() + VERTICES_PER_QUAD > MAX_VERTICES) {
            drawPending();
        }
        // Element by element: push() runs per span and per glyph, and the vectors' range and fill inserts are
        // out-of-line calls around copies of a few bytes (a quarter of a span-heavy frame).
        for (size_t corner = 0; corner < VERTICES_PER_QUAD; corner++) {
            target->positions.push_back(positions[corner]);
        }
        if (texCoords != nullptr) {
            for (size_t corner = 0; corner < VERTICES_PER_QUAD; corner++) {
                target->texCoords.push_back(texCoords[corner]);
            }
        }
        if (m_colorPerVertex) {
            for (size_t corner = 0; corner < VERTICES_PER_QUAD; corner++) {
                target->colors.push_back(m_color);
            }
        }
    }

    // The indices of `mesh`'s quads (MESH_INDICES).
    [[nodiscard]] static SkSpan<const uint16_t> indices(const Mesh &mesh) {
        return {MESH_INDICES.data(), mesh.vertexCount() / VERTICES_PER_QUAD * INDICES_PER_QUAD};
    }

    void draw(const Mesh &mesh, const bool withColors) const {
        // kModulate: with per-vertex colors the mesh paint is white, so the
        // result is vertex color x atlas alpha (an alpha-only shader yields
        // the paint color times the coverage); without an atlas the vertex
        // color is the source.
        SkASSERT(mesh.texCoords.empty() || mesh.texCoords.size() == mesh.positions.size());   // a batch is textured or not
        if (m_meshVertices) {
            m_twoPass->drawPasses(m_canvas, m_meshPaint.refShader(), m_secondPaint.refShader(), mesh.vertices,
                                  mesh.vertexBounds, indices(mesh));
            return;
        }
        const sk_sp<SkVertices> vertices = SkVertices::MakeCopy(SkVertices::kTriangles_VertexMode,
                                                                static_cast<int>(mesh.positions.size()),
                                                                mesh.positions.data(),
                                                                mesh.texCoords.empty() ? nullptr
                                                                                       : mesh.texCoords.data(),
                                                                withColors ? mesh.colors.data() : nullptr,
                                                                static_cast<int>(indices(mesh).size()),
                                                                indices(mesh).data());
        if (withColors) {
            SkPaint white = m_meshPaint;
            white.setColor(SK_ColorWHITE);
            m_canvas->drawVertices(vertices, SkBlendMode::kModulate, white);
        } else {
            m_canvas->drawVertices(vertices, SkBlendMode::kModulate, m_meshPaint);
            if (m_twoPass != nullptr) {
                m_canvas->drawVertices(vertices, SkBlendMode::kModulate, m_secondPaint);
            }
        }
    }

    // Layer `depth` (0 is the base); the vectors of a used layer are kept.
    Mesh *layer(const size_t depth) {
        if (depth == 0) {
            return &m_base;
        }
        while (m_layerCount < depth) {
            if (m_layerCount == m_layers.size()) {
                m_layers.emplace_back();
            }
            m_layerCount++;
        }
        return &m_layers[depth - 1];
    }

    void drawPending() {
        if (m_canvas != nullptr && m_base.vertexCount() > 0) {
            if (m_observer != nullptr) {
                m_observer->beforeUpload();
                m_observer->beforeDraw();
            }
            draw(m_base, m_colorPerVertex);
            for (size_t layerIndex = 0; layerIndex < m_layerCount; layerIndex++) {
                draw(m_layers[layerIndex], m_colorPerVertex);
            }
        }
        m_base.clear();
        for (size_t layerIndex = 0; layerIndex < m_layerCount; layerIndex++) {
            m_layers[layerIndex].clear();
        }
        m_layerCount = 0;
        m_tracked.setEmpty();
    }

    SKQuadBatchObserver *m_observer = nullptr;
    SkCanvas *m_canvas = nullptr;
    SkRect m_clipBounds = SkRect::MakeEmpty();   // the canvas clip in local coordinates, under m_splitOnOverlap
    SkPaint m_paint;          // the batch key: the paint, color white if colors are merged
    SkPaint m_meshPaint;      // the first paint of the batch, with the atlas as its shader
    SkPaint m_secondPaint;    // the second pass (SKQuadBatchTwoPass)
    struct PaintCacheEntry {
        uint32_t atlasID;
        const SKQuadBatchTwoPass *passes;
        int passKey;
        SkPaint key;        // the paint begin() was given
        SkPaint meshPaint;
        SkPaint secondPaint;
    };
    static constexpr size_t PAINT_CACHE_SIZE = 16;   // the last few (atlas, paint, passes) begun: a glyph list's colors
    std::vector<PaintCacheEntry> m_paintCache;   // begin()'s atlas paints, most recent first
    const SKQuadBatchTwoPass *m_twoPass = nullptr;
    int m_twoPassKey = 0;
    bool m_colorPerVertex = false;     // a second color arrived, or passes that take it per vertex: the meshes' colors are filled
    bool m_splitOnOverlap = false;     // a runtime blender or two passes: overlapping quads do not share a draw
    bool m_meshVertices = false;       // passes that take the color per vertex: the meshes hold SKMeshVertex
    SkColor m_color = SK_ColorWHITE;   // of the quads being added
    sk_sp<SkImage> m_atlasImage;
    Mesh m_base;                       // the quads of the batch, or its first layer
    std::vector<Mesh> m_layers;        // quads overlapping an earlier layer's, drawn after it
    size_t m_layerCount = 0;           // layers in use; the rest keep their vectors for reuse
    SkRect m_tracked = SkRect::MakeEmpty();   // the union of the tracked overlap extents (overlaps()'s quick test)
};

#endif /* SKQuadBatch_h_Included */
