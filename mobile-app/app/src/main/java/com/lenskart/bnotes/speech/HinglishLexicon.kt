package com.lenskart.bnotes.speech

import java.text.Normalizer

/**
 * Whole-word spellings for English heard in Hindi speech. Each line is one
 * English word followed by its attested or hand-reviewed spellings. Keep
 * ambiguous Hindi words (बस, पास, वन, काफी, etc.) out of this table.
 * Word counts from IndicVoices-Hinglish train, see assets/licenses/hinglish/NOTICE.
 */
internal object HinglishLexicon {
    fun key(word: String): String =
        Normalizer.normalize(word, Normalizer.Form.NFD).replace("़", "")

    private val spellings = buildMap {
        WORDS.trim().lineSequence().forEach { line ->
            val forms = line.split(' ')
            for (i in 1 until forms.size) put(forms[i], forms.first())
        }
    }

    operator fun get(key: String): String? = spellings[key]
}

private const val WORDS = """
access एक्सेस
according अकॉर्डिंग
account अकाउंट एकाउंट
acting एक्टिंग
action एक्शन
adapter अडैप्टर एडाप्टर
addiction एडिक्शन
address अड्रेस एड्रेस ऐड्रेस
advance एडवांस
agency एजेंसी
agenda एजेंडा
AI एआई
airport एयरपोर्ट
allergy एलर्जी
allow अलाओ
Amazon अमेजन अमेजॉन
amount अमाउंट
Android एंड्राइड एंड्रॉइड एंड्रॉयड एन्ड्रॉयड
API एपीआई
app एप ऐप
Apple एप्पल ऐपल ऐप्पल
application एप्लिकेशन एप्लीकेशन ऐप्लिकेशन
applications एप्लिकेशन्स एप्लीकेशन्स
appointment अपॉइंटमेंट अपॉइन्टमेंट
approval अप्रूवल
approve अप्रूव
approved अप्रूव्ड
apps एप्स ऐप्स
archive आर्काइव
area एरिया
arrow एरो ऐरो
art आर्ट
assignment असाइनमेंट
attach अटैच
attachment अटैचमेंट
attendance अटेंडेंस
audio आडियो ऑडियो
available अवेलेबल
bad बैड
bag बैग
balance बैलेंस
bank बैंक
battery बैटरी
bed बेड
best बेस्ट
better बेटर
bike बाइक
birthday बर्थडे
blood ब्लड
blouse ब्लाउज
Bluetooth ब्लूटूथ
bold बोल्ड
book बुक
booked बुक्ड
booking बुकिंग
bottle बॉटल बोटल
box बॉक्स
branch ब्रांच
bread ब्रेड
break ब्रेक
breakfast ब्रेकफास्ट
bridge ब्रिज
browser ब्राउजर
brush ब्रश
budget बजट
build बिल्ड
business बिजनेस
button बटन
cab कैब
cable केबल
cake केक
calculator कैलकुलेटर
calendar कैलेंडर
call कॉल
calling कॉलिंग
camera कैमरा
camp कैंप
cancel कैंसिल
cancer कैंसर
card कार्ड
cash कैश
centre सेंटर सेन्टर
certificate सर्टिफिकेट
chance चांस
change चेंज
changes चेंजेस
channel चैनल
chapter चैप्टर
charge चार्ज
charger चार्जर
charges चार्जेज
charging चार्जिंग
chat चैट
check चेक
checkup चेकअप
chicken चिकन
chocolate चॉकलेट
class क्लास
classic क्लासिक
click क्लिक
client क्लाइंट
clinic क्लिनिक क्लीनिक
close क्लोज
cloth क्लॉथ
cloud क्लाउड
coaching कोचिंग
code कोड
coding कोडिंग
coffee कॉफी
college कॉलेज
colony कॉलोनी
color कलर
command कमांड
comment कमेंट
comments कमेंट्स
companies कम्पनीज
company कंपनी कम्पनी
complete कंप्लीट
computer कंप्युटर कंप्यूटर कम्प्युटर कम्प्यूटर
concrete कंक्रीट
confirm कंफर्म कन्फर्म
connect कनेक्ट
connection कनेक्शन
continue कंटिन्यू
cooler कूलर
copy कॉपी
corporate कॉरपोरेट
cost कॉस्ट
costly कॉस्टली
course कोर्स
CPU सीपीयू
credit क्रेडिट
cricket क्रिकेट
current करंट
customer कस्टमर
cutting कटिंग
daily डेली
dance डांस
dancing डांसिंग
dark डार्क
data डाटा डेटा
database डाटाबेस डेटाबेस
date डेट
day डे
deadline डेडलाइन
debit डेबिट
debug डिबग डीबग
decide डिसाइड
decision डिसिजन डिसीजन
degree डिग्री
delete डिलीट
deliver डिलीवर
delivery डिलिवरी डिलीवरी
demo डेमो
deploy डिप्लॉय
design डिजाइन डिजाईन
designing डिजाइनिंग
designs डिजाइंस
desktop डेस्कटॉप
detail डिटेल
details डिटेल्स
device डिवाइस
devices डिवाइसेज
digital डिजिटल
dinner डिनर
direct डायरेक्ट
disconnect डिस्कनेक्ट
discount डिस्काउंट
discuss डिस्कस
discussion डिस्कशन
display डिस्प्ले
distance डिस्टेंस
doctor डाक्टर डॉक्टर
document डाक्यूमेंट डॉक्युमेंट डॉक्यूमेंट
documents डॉक्युमेंट्स डॉक्यूमेंट्स
done डन
double डबल
down डाउन
download डाउनलोड
drawing ड्राइंग ड्रॉइंग
dress ड्रेस
drive ड्राइव
driver ड्राइवर
driving ड्राइविंग
duplicate डुप्लीकेट
earphones इयरफोन ईयरफोन
edit एडिट
education एजुकेशन
electricity इलेक्ट्रिसिटी
email इमेल ईमेल
emergency इमरजेंसी
engine इंजन
engineering इंजीनियरिंग
English इंगलिश इंग्लिश
enjoy एंजॉय एन्जॉय
entry एंट्री
error एरर
evening ईवनिंग
event इवेंट
exam एग्जाम
example एग्जांपल एग्जाम्पल
experience एक्सपीरिएन्स एक्सपीरियंस
extra एक्स्ट्रा
facial फेशियल
family फैमिली
famous फेमस
fast फास्ट
favorite फेवरेट
feature फीचर
features फीचर्स
feedback फीडबैक
feel फील
feet फीट
fever फीवर
field फील्ड
file फाइल
files फाइल्स
final फाइनल
finalize फाइनलाइज
finance फाइनेंस
find फाइंड
finishing फिनिशिंग
fitness फिटनेस
flavour फ्लेवर
flight फ्लाइट
folder फोल्डर
follow फॉलो
follow-up फॉलोअप
font फॉन्ट फोंट
food फूड
football फुटबाल फुटबॉल
form फॉर्म
format फॉरमैट फॉर्मेट
forward फॉरवर्ड
free फ्री
Friday फ्राइडे
friend फ्रेंड
friends फ्रेंड्स
fruit फ्रूट
function फंक्शन
fund फंड
game गेम
garage गैरेज
gas गैस
glass ग्लास
gold गोल्ड
golden गोल्डन
good गुड
Google गूगल
GPS जीपीएस
graduation ग्रेजुएशन
great ग्रेट
gym जिम
happy हैप्पी
hardware हार्डवेयर
headphones हेडफोन हेडफोन्स
health हेल्थ
heavy हैवी
height हाइट
hello हेलो हेल्लो हैलो
help हेल्प
hero हीरो
heroine हीरोइन
hockey हॉकी
hospital हॉस्पिटल
hostel हॉस्टल
hotel होटल
hotspot हॉटस्पॉट
icon आइकन आइकॉन आईकन
ID आईडी
ignore इग्नोर
inbox इनबॉक्स
info इन्फो
information इंफॉर्मेशन इन्फॉर्मेशन
input इनपुट
insert इंसर्ट
Instagram इंस्टाग्राम
install इंस्टाल इंस्टॉल
internet इंटरनेट इन्टरनेट
interview इंटरव्यू
invoice इनवॉइस इनवॉयस
iPad आइपैड आईपैड
iPhone आइफोन आईफोन
issue इश्यू
job जॉब
join जॉइन
joint जॉइंट
juice जूस
just जस्ट
keyboard कीबोर्ड
language लैंग्वेज
laptop लैपटाप लैपटॉप
last लास्ट
leakage लीकेज
left लेफ्ट
level लेवल
library लाइब्रेरी
license लाइसेंस
light लाइट
line लाइन
link लिंक
Linux लिनक्स
list लिस्ट
local लोकल
location लोकेशन
login लॉगिन
logout लॉगआउट
loss लॉस
lunch लंच
Mac मैक
MacBook मैकबुक मैकबूक
management मैनेजमेंट
manager मैनेजर
marble मार्बल
market मार्केट
match मैच
material मेटेरियल मैटेरियल
media मीडिया
medical मेडिकल
medicine मेडिसिन
medium मीडियम
meeting मीटिंग
meetings मीटिंग्स
member मेंबर
memory मेमोरी
menu मेनू मेन्यू
message मेसेज मैसेज
messages मेसेजेस मैसेजेस
metro मेट्रो
mic माइक
microphone माइक्रोफोन
Microsoft माइक्रोसॉफ्ट
mix मिक्स
mobile मोबाइल मोबाईल
model मॉडल
Monday मंडे
monitor मॉनिटर
morning मॉर्निंग
mouse माउस
movie मूवी
music म्यूजिक
need नीड
network नेटवर्क
new न्यू
news न्यूज
next नेक्स्ट
nice नाइस
noise नॉइज नॉइस
normal नॉर्मल
normally नॉर्मली
note नोट
notes नोट्स
notification नोटिफिकेशन
number नंबर नम्बर
offer ऑफर
office आफिस ऑफिस
offline आफलाइन ऑफलाइन
okay ओके
online ऑनलाइन ओनलाइन
open ओपन
option ऑप्शन
options ऑप्शन्स
order आर्डर ऑर्डर
original ओरिजिनल
output आउटपुट
oxygen ऑक्सीजन
pack पैक
pad पैड
page पेज
painting पेंटिंग पेन्टिन्ग
paper पेपर
parents पेरेंट्स पैरेंट्स
park पार्क
parking पार्किंग
party पार्टी
password पासवर्ड
paste पेस्ट
patient पेशेंट
payment पेमेंट
Paytm पेटीएम
PDF पीडीएफ
penalty पेनल्टी
pencil पेंसिल
pending पेंडिंग
perfect परफेक्ट
performance परफॉरमेंस परफॉर्मेंस
phone फोन
photo फोटो
photographer फोटोग्राफर
photos फोटोज
photoshoot फोटोशूट
pipe पाइप
pitch पिच
Pixel पिक्सल पिक्सेल
pizza पिज्जा
plan प्लान
planning प्लानिंग
plate प्लेट
platform प्लेटफार्म प्लेटफॉर्म
player प्लेयर
please प्लीज
plus प्लस
point पॉइंट
points पॉइंट्स
pool पूल
powder पाउडर
practice प्रेक्टिस प्रैक्टिस
presentation प्रेजेंटेशन प्रेजेन्टेशन
pressure प्रेशर
price प्राइस
principal प्रिंसिपल
print प्रिंट
printer प्रिंटर
private प्राइवेट
problem प्राब्लम प्रॉब्लम प्रोब्लम
processor प्रोसेसर
product प्रोडक्ट
profile प्रोफाइल
program प्रोग्राम
programming प्रोग्रामिंग
project प्रॉजेक्ट प्रोजेक्ट
proper प्रॉपर
protein प्रोटीन
public पब्लिक
quality क्वालिटी
radio रेडियो
RAM रैम
range रेंज
rate रेट
reading रीडिंग
ready रेडी
readymade रेडीमेड
really रियली
recognition रिकग्निशन
record रिकार्ड रिकॉर्ड
recording रिकार्डिंग रिकॉर्डिंग
reel रील
refund रिफंड
reject रिजेक्ट
release रिलीज
reminder रिमाइंडर
remix रिमिक्स
rent रेंट
reply रिप्लाई
report रिपोर्ट
reports रिपोर्ट्स
request रिक्वेस्ट
research रिसर्च
reset रिसेट रीसेट
restart रीस्टार्ट
restaurant रेस्टोरेंट रेस्तराँ
review रिव्यू
ring रिंग
road रोड
room रूम
routine रूटीन
running रनिंग
sample सैंपल
Samsung सैमसंग
sandwich सैंडविच
Saturday सैटरडे
schedule शेड्युल शेड्यूल
school इस्कूल स्कूल
science साइंस
screen स्क्रीन
search सर्च
seat सीट
second सेकंड
sector सेक्टर
select सिलेक्ट सेलेक्ट
send सेंड सेन्ड
senior सीनियर
serial सीरियल
series सीरीज
server सर्वर
service सर्विस
session सेशन
setting सेटिंग
settings सेटिंग्स
shampoo शैम्पू
share शेयर
sheet शीट
shirt शर्ट
shop शॉप
shopping शॉपिंग
short शॉर्ट
shortcut शॉर्टकट
show शो
side साइड
size साइज
slide स्लाइड
slides स्लाइड्स
slow स्लो
social सोशल
software साफ्टवेयर सॉफ्टवेयर
solution सॉल्यूशन सोल्यूशन
something समथिंग
song सॉन्ग
sorry सॉरी
sound साउंड
south साउथ
space स्पेस
speaker स्पीकर
speakers स्पीकर्स
speech स्पीच
speed स्पीड
sport स्पोर्ट
sports स्पोर्ट्स
start स्टार्ट
state स्टेट
station स्टेशन
status स्टेटस
stop स्टॉप
storage स्टोरेज
store स्टोर
stove स्टोव
strawberry स्ट्रॉबेरी
streaming स्ट्रीमिंग
student स्टूडेंट
students स्टूडेंट्स
subject सब्जेक्ट
suggestion सजेशन
summary समरी
Sunday संडे
support सपोर्ट
Swiggy स्विग्गी
system सिस्टम
tab टैब
table टेबल
tablet टैबलेट
tag टैग
tailor टेलर
tank टैंक
target टारगेट
task टास्क
tasks टास्क्स
tasty टेस्टी टैस्टी
taxi टैक्सी
teacher टीचर
teachers टीचर्स
team टीम
technology टेक्नोलॉजी
temperature टेम्प्रेचर
tennis टेनिस
terminal टर्मिनल
test टेस्ट
testing टेस्टिंग
text टेक्सट टेक्स्ट
thank थैंक
thanks थैंक्स
Thursday थर्सडे
ticket टिकट
tiffin टिफिन
tile टाइल
time टाइम
timeline टाइमलाइन
timing टाइमिंग
today टुडे
toilet टॉयलेट
tomorrow टुमारो टुमॉरो
top टॉप
topic टॉपिक
total टोटल
touch टच
tough टफ
tour टूर
tournament टूर्नामेंट
traffic ट्रैफिक
train ट्रेन
training ट्रेनिंग
transaction ट्रांजेक्शन ट्रांजैक्शन
transcript ट्रांसक्रिप्ट
transcription ट्रांसक्रिप्शन
transfer ट्रांसफर
travel ट्रेवल ट्रैवल
traveller ट्रैवलर
treatment ट्रीटमेंट
trip ट्रिप
Tuesday ट्यूजडे ट्यूसडे
tutorial ट्यूटोरियल
tutorials ट्यूटोरियल्स
type टाइप
uniform यूनिफार्म यूनिफॉर्म
unique यूनिक
update अपडेट
upgrade अपग्रेड
upload अपलोड
USB यूएसबी
use यूज
variable वेरिएबल
version वर्जन वर्शन
video विडियो वीडियो
view व्यू
virus वायरस
visit विजिट
voice वॉइस वॉयस
volume वॉल्यूम
want वांट वॉन्ट
water वाटर वॉटर
website वेबसाइट
wedding वेडिंग
Wednesday वेडनेसडे वेनसडे
week वीक
weekend वीकेंड
welcome वेलकम
western वेस्टर्न
WhatsApp वाट्सएप व्हाट्सएप व्हाट्सऐप
white व्हाइट
Wi-Fi वाईफाई
wife वाइफ
window विंडो
Windows विंडोज विन्डोज
work वर्क
working वर्किंग
workout वर्कआउट
workspace वर्कस्पेस
yesterday येस्टरडे
YouTube यूट्यूब
"""
