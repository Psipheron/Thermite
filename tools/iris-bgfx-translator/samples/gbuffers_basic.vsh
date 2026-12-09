#version 120
attribute vec4 Position;
attribute vec2 UV0;
varying vec2 texcoord;
varying vec4 vertexColor;
void main() {
    gl_Position = gl_ModelViewProjectionMatrix * gl_Vertex;
    texcoord = gl_MultiTexCoord0.xy;
    vertexColor = gl_Color;
}
