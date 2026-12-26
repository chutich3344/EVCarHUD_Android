@file:Suppress("UNUSED_PARAMETER","unused")
package android.graphics
class PointF(@JvmField var x: Float, @JvmField var y: Float)
class RectF(@JvmField var left: Float=0f, @JvmField var top: Float=0f, @JvmField var right: Float=0f, @JvmField var bottom: Float=0f) {
    constructor() : this(0f,0f,0f,0f)
    fun set(l: Float,t: Float,r: Float,b: Float){left=l;top=t;right=r;bottom=b}
    fun width()=right-left; fun height()=bottom-top; fun centerX()=(left+right)/2; fun centerY()=(top+bottom)/2
}
class Path { fun moveTo(x:Float,y:Float){}; fun lineTo(x:Float,y:Float){}; fun close(){}; fun reset(){}; fun arcTo(r:RectF,a:Float,b:Float,c:Boolean){}; fun arcTo(r:RectF,a:Float,b:Float){}
  fun quadTo(a:Float,b:Float,c:Float,d:Float){}; fun addRoundRect(r:RectF,a:Float,b:Float,d:Direction){}; fun addCircle(a:Float,b:Float,c:Float,d:Direction){}; enum class Direction{CW,CCW} }
open class Shader { enum class TileMode{CLAMP} }
class LinearGradient : Shader { constructor(a:Float,b:Float,c:Float,d:Float,e:IntArray,f:FloatArray?,t:Shader.TileMode); constructor(a:Float,b:Float,c:Float,d:Float,e:Int,f:Int,t:Shader.TileMode) }
class Typeface { companion object { val DEFAULT_BOLD=Typeface(); val SANS_SERIF=Typeface(); const val NORMAL=0; const val BOLD=1; fun create(s:String,i:Int)=Typeface(); fun create(s:Typeface,i:Int)=Typeface(); fun create(s:Typeface,i:Int,b:Boolean)=Typeface() } }
class Paint(f:Int=0) { companion object{ const val ANTI_ALIAS_FLAG=1 }
  enum class Style{STROKE,FILL,FILL_AND_STROKE}; enum class Cap{ROUND,SQUARE,BUTT}; enum class Join{ROUND,MITER,BEVEL}; enum class Align{LEFT,CENTER,RIGHT}
  class FontMetrics{ @JvmField var ascent=0f; @JvmField var descent=0f }
  var color=0; var style=Style.FILL; var strokeCap=Cap.BUTT; var strokeJoin=Join.MITER; var textAlign=Align.LEFT; var strokeWidth=0f; var alpha=255; var shader:Shader?=null; var typeface:Typeface?=null; var textSize=0f; var letterSpacing=0f
  val fontMetrics=FontMetrics(); fun measureText(s:String)=0f; fun setShadowLayer(a:Float,b:Float,c:Float,d:Int){}; fun clearShadowLayer(){} }
class Canvas { fun save()=0; fun restore(){}; fun clipRect(a:Float,b:Float,c:Float,d:Float)=true; fun drawColor(c:Int){}; fun drawPath(p:Path,q:Paint){}; fun drawText(s:String,a:Float,b:Float,p:Paint){}
  fun drawRect(a:Float,b:Float,c:Float,d:Float,p:Paint){}; fun drawRect(r:RectF,p:Paint){}; fun drawRoundRect(r:RectF,a:Float,b:Float,p:Paint){}; fun drawCircle(a:Float,b:Float,c:Float,p:Paint){}; fun drawLine(a:Float,b:Float,c:Float,d:Float,p:Paint){}; fun drawArc(r:RectF,a:Float,b:Float,c:Boolean,p:Paint){} 
  fun translate(a:Float,b:Float){}; fun scale(a:Float,b:Float){}; fun rotate(a:Float){} }
