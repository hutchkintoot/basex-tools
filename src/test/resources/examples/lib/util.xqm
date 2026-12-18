(:~ Utility functions. :)
module namespace u = "urn:example:util";

declare namespace rest = "http://exquery.org/ns/restxq";

declare variable $u:greeting := "Hello";

(:~ Greets someone. :)
declare function u:greet($name as xs:string) as xs:string {
  $u:greeting || ", " || $name
};

declare function u:shout($name as xs:string, $punct as xs:string := "!") as xs:string {
  u:greet($name) || $punct
};

declare
  %rest:path("/hello/{$who}")
  %rest:GET
  %output:method("text")
function u:hello($who as xs:string) {
  u:greet($who)
};

declare %private function u:secret() {
  42
};
