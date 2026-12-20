#version 330

// A textured quad cut to a rounded box. Same vertex format as rounded_rect, used differently:
// UV0 = texture coordinates, UV1 = position relative to the center of the rounded box (GUI px * 8),
// UV2 = radii * 2 packed like rounded_rect, LineWidth = half size of the box * 4 packed as x | y << 12.

layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
    mat4 TextureMat;
};
layout(std140) uniform Projection {
    mat4 ProjMat;
};

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV1;
in ivec2 UV2;
in float LineWidth;

out vec4 vertexColor;
out vec2 texCoord0;
out vec2 localPos;
flat out vec2 halfSize;
flat out vec4 radii;

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
    vertexColor = Color;
    texCoord0 = UV0;
    localPos = vec2(UV1) / 8.0;
    int h = int(LineWidth + 0.5);
    halfSize = vec2(float(h & 4095), float((h >> 12) & 4095)) / 4.0;
    int a = UV2.x & 0xFFFF;
    int b = UV2.y & 0xFFFF;
    radii = vec4(float(a & 0xFF), float((a >> 8) & 0xFF), float(b & 0xFF), float((b >> 8) & 0xFF)) / 2.0;
}
