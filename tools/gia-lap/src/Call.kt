package com.kevin.evcarhud
import android.graphics.Canvas
fun lane(c: Canvas,o:FloatArray,cam:Cam,d:List<Detection>,us:Long,kmh:Float,hood:Float,mode:Int,lag:Float)=HudRenderer.draw(c,o,cam,1280,d,us,warnSpeedKmh=kmh,srcH=720,hoodFrac=hood,roadMode=mode,lagS=lag,labels=false)

fun det(c:Int,s:Float,a:Float,b:Float,x:Float,y:Float,cut:Boolean)=Detection(c,s,a,b,x,y,cut=cut)
fun lamp(s:Float,a:Float,b:Float,x:Float,y:Float,l:Int)=Detection(9,s,a,b,x,y,light=l)
fun vd(x: List<String>)=Detection(x[1].toInt(),x[2].toFloat(),x[3].toFloat(),x[4].toFloat(),x[5].toFloat(),x[6].toFloat(),cut=x[7]=="1",light=x[8].toInt())
