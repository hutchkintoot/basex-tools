xquery version "4.0";
(: A main module that uses the library next to it. :)
import module namespace u = "urn:example:util" at "lib/util.xqm";

declare variable $title as xs:string external := "Books";

<html>
  <h1 class="{ lower-case($title) }">{ $title }</h1>
  { for $n in 1 to 3 return <p>{ u:greet("reader " || $n) }</p> }
</html>
