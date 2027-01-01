#version 450
layout(location=0) out vec3 c;
void main(){
  vec2 p[3]=vec2[](vec2(-.8,-.8),vec2(.8,-.8),vec2(0,.8));
  bool near=gl_InstanceIndex==0;
  c=near?vec3(0,1,0):vec3(1,0,0);
  gl_Position=vec4(p[gl_VertexIndex],near?0.2:0.8,1);
}
