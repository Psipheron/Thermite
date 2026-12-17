#version 120
/* DRAWBUFFERS:0 */
varying vec2 texcoord;
varying vec4 vertexColor;
uniform sampler2D gtexture;
void main() {
    gl_FragColor = texture2D(gtexture, texcoord) * vertexColor;
}
