#version 330

// The glow of entity(glow = ...): the picture-in-picture texture of the entity, drawn as a ring in the vertex color
// around the model. Only pixels outside the model with a model pixel at most RADIUS texels away get the color, so the
// ring never covers the model and the order of the two blits does not matter.

layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
    mat4 TextureMat;
};

uniform sampler2D Sampler0;

in vec2 texCoord0;
in vec4 vertexColor;

out vec4 fragColor;

const int RADIUS = 2;

void main() {
    if (texture(Sampler0, texCoord0).a > 0.0) {
        discard;
    }
    vec2 texel = 1.0 / vec2(textureSize(Sampler0, 0));
    float near = 0.0;
    for (int x = -RADIUS; x <= RADIUS; x++) {
        for (int y = -RADIUS; y <= RADIUS; y++) {
            near = max(near, texture(Sampler0, texCoord0 + vec2(x, y) * texel).a);
        }
    }
    if (near == 0.0) {
        discard;
    }
    fragColor = vertexColor * ColorModulator;
}
